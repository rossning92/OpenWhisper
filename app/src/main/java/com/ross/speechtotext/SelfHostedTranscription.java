package com.ross.speechtotext;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import androidx.preference.PreferenceManager;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
    private ExecutorService encoderWorker;
    private Future<File> encoded;
    // These fields belong to the encoder worker.
    private File opusFile;
    private OpusAudio encoder;
    private volatile IOException encodingFailure;
    private Call active;
    private volatile boolean closed;

    SelfHostedTranscription(Context context) {
        this.context = context.getApplicationContext();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        baseUrl = prefs.getString(URL_KEY, "http://127.0.0.1:8000/v1").trim();
        model = prefs.getString(MODEL_KEY, "Qwen/Qwen3-ASR-1.7B").trim();
    }

    void validate() throws IOException {
        if (Build.VERSION.SDK_INT < 29) {
            throw new IOException(context.getString(R.string.self_hosted_opus_required));
        }
        if (HttpUrl.parse(baseUrl) == null || model.isEmpty()) {
            throw new IOException(context.getString(R.string.self_hosted_invalid));
        }
    }

    synchronized void start(int sampleRate) {
        if (closed) return;
        encoderWorker = Executors.newSingleThreadExecutor();
        encoderWorker.execute(() -> {
            try {
                opusFile = File.createTempFile("recording-", ".ogg", context.getCacheDir());
                encoder = new OpusAudio(sampleRate, opusFile);
            } catch (IOException | RuntimeException error) {
                failEncoding(error);
            }
        });
    }

    synchronized void feed(byte[] pcm) {
        if (encoderWorker == null || closed || encoded != null) return;
        byte[] chunk = pcm.clone();
        encoderWorker.execute(() -> {
            if (encoder == null || closed) return;
            try {
                encoder.write(chunk);
            } catch (IOException | RuntimeException error) {
                failEncoding(error);
            }
        });
    }

    private synchronized Future<File> finishEncoding() throws IOException {
        if (closed) throw new IOException(context.getString(R.string.recording_cancelled));
        if (encoderWorker == null) throw new IOException(context.getString(R.string.transcription_did_not_start));
        if (encoded == null) {
            encoded = encoderWorker.submit(() -> {
                if (encodingFailure != null) throw encodingFailure;
                try {
                    encoder.finish();
                    encoder.close();
                    encoder = null;
                    return opusFile;
                } catch (IOException | RuntimeException error) {
                    failEncoding(error);
                    throw encodingFailure;
                }
            });
        }
        return encoded;
    }

    private void failEncoding(Exception error) {
        encodingFailure = new IOException(context.getString(R.string.self_hosted_opus_failed), error);
        Log.w("SelfHostedTranscription", "Opus encoding failed", error);
        releaseEncoder();
    }

    private void releaseEncoder() {
        if (encoder != null) {
            try { encoder.close(); }
            catch (RuntimeException error) { Log.w("SelfHostedTranscription", "Encoder release failed", error); }
            encoder = null;
        }
        if (opusFile != null) {
            opusFile.delete();
            opusFile = null;
        }
    }

    boolean canRetry() {
        return !closed && encodingFailure == null;
    }

    String transcribe() throws Exception {
        long started = SystemClock.elapsedRealtime();
        File file;
        try {
            file = finishEncoding().get();
        } catch (ExecutionException error) {
            if (encodingFailure != null) throw encodingFailure;
            throw error;
        }
        Log.i("SelfHostedTranscription", "Uploading Opus: " + file.length() + " bytes, finalizeMs="
                + (SystemClock.elapsedRealtime() - started));
        String text = upload(file);
        Log.i("SelfHostedTranscription", "Opus postSendMs=" + (SystemClock.elapsedRealtime() - started));
        return text;
    }

    private String upload(File file) throws Exception {
        HttpUrl url = HttpUrl.get(baseUrl.replaceFirst("/+$", "") + "/audio/transcriptions");
        RequestBody body = new MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart("file", "recording.ogg", RequestBody.create(file, MediaType.get("audio/ogg")))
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

    @Override public synchronized void close() {
        closed = true;
        if (active != null) active.cancel();
        if (encoderWorker != null) {
            encoderWorker.execute(this::releaseEncoder);
            encoderWorker.shutdown();
            encoderWorker = null;
        }
    }
}
