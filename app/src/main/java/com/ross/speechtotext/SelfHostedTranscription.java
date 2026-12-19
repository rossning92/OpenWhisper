package com.ross.speechtotext;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.preference.PreferenceManager;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.json.JSONObject;

final class SelfHostedTranscription implements AutoCloseable {
    static final String KEY = "self_hosted";
    static final String URL_KEY = "self_hosted_url";
    static final String MODEL_KEY = "self_hosted_model";
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build();
    private final Context context;
    private final String baseUrl;
    private final String model;
    private Call active;
    private boolean closed;

    SelfHostedTranscription(Context context) {
        this.context = context.getApplicationContext();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        baseUrl = prefs.getString(URL_KEY, "http://127.0.0.1:8000/v1").trim();
        model = prefs.getString(MODEL_KEY, "Qwen/Qwen3-ASR-1.7B").trim();
    }

    void validate() throws IOException {
        if (HttpUrl.parse(baseUrl) == null || model.isEmpty()) {
            throw new IOException(context.getString(R.string.self_hosted_invalid));
        }
    }

    String transcribe(byte[] pcm, int sampleRate) throws Exception {
        validate();
        HttpUrl url = HttpUrl.get(baseUrl.replaceFirst("/+$", "") + "/audio/transcriptions");
        RequestBody body = new MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart("file", "recording.wav",
                        RequestBody.create(wav(pcm, sampleRate), MediaType.get("audio/wav")))
                .build();
        Call call = CLIENT.newCall(new Request.Builder().url(url).post(body).build());
        synchronized (this) {
            if (closed) throw new IOException(context.getString(R.string.recording_cancelled));
            active = call;
        }
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) {
                throw new IOException(context.getString(R.string.self_hosted_http_error, response.code()));
            }
            if (response.body() == null) throw new IOException(context.getString(R.string.transcription_failed));
            String text = new JSONObject(response.body().string()).getString("text").trim();
            // Qwen3-ASR vLLM versions may return the language header with the transcript.
            return text.replaceFirst("^language [^<]*<asr_text>", "").trim();
        } finally {
            synchronized (this) { active = null; }
        }
    }

    private static byte[] wav(byte[] pcm, int sampleRate) {
        ByteBuffer buffer = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(36 + pcm.length);
        buffer.put(new byte[]{'W', 'A', 'V', 'E', 'f', 'm', 't', ' '}).putInt(16);
        buffer.putShort((short) 1).putShort((short) 1).putInt(sampleRate);
        buffer.putInt(sampleRate * 2).putShort((short) 2).putShort((short) 16);
        buffer.put(new byte[]{'d', 'a', 't', 'a'}).putInt(pcm.length).put(pcm);
        return buffer.array();
    }

    @Override public synchronized void close() {
        closed = true;
        if (active != null) active.cancel();
    }
}
