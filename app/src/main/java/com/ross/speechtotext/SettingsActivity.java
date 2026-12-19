package com.ross.speechtotext;

import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

public class SettingsActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        com.google.android.material.color.DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction()
                    .replace(android.R.id.content, new SettingsFragment())
                    .commit();
        }
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle(getApplicationInfo().loadLabel(getPackageManager()));
        }
        FloatingService.startIfReady(this);
    }

    public static class SettingsFragment extends PreferenceFragmentCompat {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final ActivityResultLauncher<String[]> dictionaryPicker =
                registerForActivityResult(new ActivityResultContracts.OpenDocument(),
                        this::linkDictionary);
        private final Runnable refresh = new Runnable() {
            @Override public void run() {
                updateOfflineModel();
                handler.postDelayed(this, 1000);
            }
        };
        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferencesFromResource(R.xml.preferences, rootKey);
            EditTextPreference scriptPath = findPreference("termux_script_path");
            scriptPath.setSummaryProvider(EditTextPreference.SimpleSummaryProvider.getInstance());
            scriptPath.setOnBindEditTextListener(edit -> {
                edit.setInputType(InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                edit.setMinLines(3);
                edit.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
            });
            scriptPath.setOnPreferenceChangeListener((pref, newValue) -> {
                requireActivity().getWindow().getDecorView().post(() -> {
                    FloatingService service = FloatingService.getInstance();
                    if (service != null) service.updateTermuxButtonVisibility();
                });
                return true;
            });
            EditTextPreference dictionary = findPreference("custom_dictionary");
            dictionary.setOnBindEditTextListener(edit -> {
                edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                edit.setMinLines(1);
                edit.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
            });
            Preference filePref = findPreference("link_dictionary");
            filePref.setOnPreferenceClickListener(pref -> {
                if (DictionaryFile.selected(requireContext()) == null) {
                    openDictionaryPicker();
                } else {
                    new AlertDialog.Builder(requireContext())
                            .setTitle(R.string.pref_dictionary_file_title)
                            .setMessage(pref.getSummary())
                            .setPositiveButton(R.string.dictionary_file_change,
                                    (dialog, which) -> openDictionaryPicker())
                            .setNeutralButton(R.string.dictionary_file_unlink, (dialog, which) -> {
                                DictionaryFile.set(requireContext(), null);
                                updateDictionaryFile();
                            })
                            .setNegativeButton(android.R.string.cancel, null)
                            .show();
                }
                return true;
            });
            updateDictionaryFile();
            ListPreference modelPref = findPreference(OfflineModel.PREFERENCE);
            CharSequence[] entries = new CharSequence[OfflineModel.ALL.length + 1];
            CharSequence[] values = new CharSequence[OfflineModel.ALL.length + 1];
            for (int i = 0; i < OfflineModel.ALL.length; i++) {
                OfflineModel model = OfflineModel.ALL[i];
                int language = model == OfflineModel.PARAKEET
                        ? R.string.language_english : R.string.language_multilingual;
                entries[i] = getString(R.string.model_title, model.label, getString(language));
                values[i] = model.key;
            }
            entries[OfflineModel.ALL.length] = getString(R.string.self_hosted_model);
            values[OfflineModel.ALL.length] = SelfHostedTranscription.KEY;
            modelPref.setEntries(entries);
            modelPref.setEntryValues(values);
            modelPref.setOnPreferenceChangeListener((pref, newValue) -> {
                OfflineEngine.releaseAsync();
                requireActivity().getWindow().getDecorView().post(() -> {
                    OfflineModel model = OfflineModel.selected(requireContext());
                    updateOfflineModel();
                    if (!OfflineModel.selfHosted(requireContext()) && !model.ready(requireContext())) {
                        startActivity(new Intent(requireContext(), ModelDownloadActivity.class));
                    }
                });
                return true;
            });
            for (String key : new String[]{SelfHostedTranscription.URL_KEY, SelfHostedTranscription.MODEL_KEY}) {
                EditTextPreference setting = findPreference(key);
                setting.setSummaryProvider(EditTextPreference.SimpleSummaryProvider.getInstance());
                setting.setOnBindEditTextListener(edit -> {
                    edit.setSingleLine(true);
                    edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                            | (key.equals(SelfHostedTranscription.URL_KEY) ? InputType.TYPE_TEXT_VARIATION_URI : 0));
                });
            }
            updateOfflineModel();
            SwitchPreferenceCompat featurePref = findPreference(MainActivity.KEY_FEATURE_ENABLED);
            if (featurePref != null) {
                featurePref.setOnPreferenceChangeListener((pref, newValue) -> {
                    if ((Boolean) newValue) {
                        // Preference listeners run before the new value is persisted, so
                        // defer the readiness check until the switch has been saved.
                        requireActivity().getWindow().getDecorView().post(
                                () -> FloatingService.startIfReady(requireContext()));
                    } else {
                        FloatingService.stop(requireContext());
                    }
                    return true;
                });
            }
            Preference buttonSizePref = findPreference(MainActivity.KEY_FLOATING_BUTTON_SIZE);
            if (buttonSizePref != null) {
                buttonSizePref.setOnPreferenceChangeListener((pref, newValue) -> {
                    requireActivity().getWindow().getDecorView().post(() -> {
                        FloatingService service = FloatingService.getInstance();
                        if (service != null) service.updateControlSize();
                    });
                    return true;
                });
            }
            Preference buttonColorPref = findPreference(MainActivity.KEY_FLOATING_BUTTON_COLOR);
            if (buttonColorPref != null) {
                buttonColorPref.setOnPreferenceChangeListener((pref, newValue) -> {
                    requireActivity().getWindow().getDecorView().post(() -> {
                        FloatingService service = FloatingService.getInstance();
                        if (service != null) service.updateControlColors();
                    });
                    return true;
                });
            }
            SwitchPreferenceCompat accessibilityPref = findPreference("accessibility_status");
            if (accessibilityPref != null) {
                accessibilityPref.setOnPreferenceChangeListener((pref, newValue) -> {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    return false;
                });
            }
        }

        @Override
        public void onResume() {
            super.onResume();
            updateAccessibilityStatus();
            handler.post(refresh);
        }

        @Override public void onPause() {
            handler.removeCallbacks(refresh);
            super.onPause();
        }

        private void linkDictionary(Uri uri) {
            if (uri == null) return;
            try {
                DictionaryFile.set(requireContext(), uri);
                updateDictionaryFile();
            } catch (SecurityException error) {
                Toast.makeText(requireContext(), R.string.dictionary_link_error,
                        Toast.LENGTH_LONG).show();
            }
        }

        private void openDictionaryPicker() {
            try {
                dictionaryPicker.launch(new String[]{"*/*"});
            } catch (ActivityNotFoundException unavailable) {
                Toast.makeText(requireContext(), R.string.dictionary_picker_unavailable,
                        Toast.LENGTH_SHORT).show();
            }
        }

        private void updateDictionaryFile() {
            Uri uri = DictionaryFile.selected(requireContext());
            Preference filePref = findPreference("link_dictionary");
            filePref.setSummary(uri == null ? R.string.pref_dictionary_file_summary
                    : R.string.pref_dictionary_file_linked);
            if (uri == null) return;
            ContentResolver resolver = requireContext().getContentResolver();
            new Thread(() -> {
                String name = DictionaryFile.displayName(resolver, uri);
                if (name == null || name.isEmpty()) return;
                handler.post(() -> {
                    if (isAdded() && uri.equals(DictionaryFile.selected(requireContext()))) {
                        filePref.setSummary(name);
                    }
                });
            }, "dictionary-file-name").start();
        }

        private void updateOfflineModel() {
            ListPreference modelPref = findPreference(OfflineModel.PREFERENCE);
            boolean remote = OfflineModel.selfHosted(requireContext());
            findPreference(SelfHostedTranscription.URL_KEY).setVisible(remote);
            findPreference(SelfHostedTranscription.MODEL_KEY).setVisible(remote);
            if (remote) {
                modelPref.setEnabled(!ModelDownloadService.downloading);
                modelPref.setSummaryProvider(pref -> getString(R.string.self_hosted_model));
                return;
            }
            if (!OfflineEngine.supported()) {
                modelPref.setEnabled(true);
                modelPref.setSummaryProvider(pref -> getString(R.string.offline_unsupported));
                return;
            }
            OfflineModel model = OfflineModel.selected(requireContext());
            String status = ModelDownloadService.statusFor(model);
            modelPref.setEnabled(!ModelDownloadService.downloading);
            String summary = status != null ? status : getString(R.string.model_summary, model.label,
                    getString(model.ready(requireContext()) ? R.string.ready : R.string.download_required));
            modelPref.setSummaryProvider(pref -> summary);
        }

        private void updateAccessibilityStatus() {
            SwitchPreferenceCompat pref = findPreference("accessibility_status");
            if (pref == null) return;
            pref.setChecked(TypeAccessibilityService.isEnabled(requireContext()));
        }

    }
}
