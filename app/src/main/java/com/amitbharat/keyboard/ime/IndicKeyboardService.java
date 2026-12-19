package com.amitbharat.keyboard.ime;

import android.Manifest;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.inputmethodservice.InputMethodService;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import androidx.core.content.ContextCompat;
import com.amitbharat.keyboard.R;
import com.amitbharat.keyboard.engine.EnglishDictionary;
import com.amitbharat.keyboard.engine.HinglishTransliterator;
import com.amitbharat.keyboard.engine.KeyboardPreferences;
import com.amitbharat.keyboard.ui.MainActivity;
import com.amitbharat.keyboard.ui.VoicePermissionActivity;
import com.amitbharat.keyboard.ui.VoiceInputActivity;
import androidx.core.view.inputmethod.EditorInfoCompat;
import androidx.core.view.inputmethod.InputConnectionCompat;
import androidx.core.view.inputmethod.InputContentInfoCompat;
import androidx.core.content.FileProvider;
import android.content.ClipDescription;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class IndicKeyboardService extends InputMethodService implements
        SoftKeyboardView.OnKeyboardActionListener,
        CandidateStripView.OnCandidateClickListener,
        EmojiKeyboardView.OnEmojiSelectedListener {

    private KeyboardPreferences preferences;
    private View rootView;
    private CandidateStripView candidateStripView;
    private SoftKeyboardView softKeyboardView;
    private EmojiKeyboardView emojiKeyboardView;
    private FrameLayout keyboardContainer;

    private String currentLanguage = KeyboardPreferences.LANG_HINDI;
    private final StringBuilder composingText = new StringBuilder();
    private List<String> currentSuggestions = Collections.emptyList();

    private long lastSpaceTime = 0;
    private SpeechRecognizer speechRecognizer;
    private boolean isVoiceListening = false;
    private boolean hasVoiceComposingText = false;
    private boolean utteranceCommitted = false;
    private int voiceSessionId = 0;
    private boolean isPasswordField = false;

    private android.content.SharedPreferences sharedPreferences;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener prefListener =
            (sp, key) -> {
                if ("pref_theme".equals(key)) {
                    if (softKeyboardView != null) {
                        softKeyboardView.post(() -> softKeyboardView.resolveThemeColors());
                    }
                    if (candidateStripView != null) {
                        candidateStripView.post(() -> candidateStripView.updateTheme(preferences.getTheme()));
                    }
                } else if (KeyboardPreferences.PREF_SELECTED_LANGS.equals(key) || KeyboardPreferences.PREF_CURRENT_LANG.equals(key)) {
                    currentLanguage = preferences.getCurrentLanguage();
                    if (candidateStripView != null) {
                        candidateStripView.post(this::updateStripLanguages);
                    }
                } else if (KeyboardPreferences.PREF_NUMBER_ROW.equals(key)
                        || KeyboardPreferences.PREF_EMOJI_KEY.equals(key)
                        || KeyboardPreferences.PREF_LANG_KEY.equals(key)
                        || KeyboardPreferences.PREF_COMMA_KEY.equals(key)
                        || KeyboardPreferences.PREF_FULLSTOP_KEY.equals(key)) {
                    if (softKeyboardView != null) {
                        softKeyboardView.post(() -> softKeyboardView.rebuildLayout());
                    }
                } else if (KeyboardPreferences.PREF_SUGGESTION_STRIP.equals(key)) {
                    if (candidateStripView != null) {
                        candidateStripView.post(() -> candidateStripView.setVisibility(
                                preferences.isSuggestionStripEnabled() ? View.VISIBLE : View.GONE));
                    }
                }
            };

    private boolean isInternalSelectionUpdate = false;
    private android.widget.TextView keyPreviewOverlay;

    private static IndicKeyboardService activeInstance;

    public static IndicKeyboardService getActiveInstance() {
        return activeInstance;
    }

    public static void onVoiceTranscriptionReceived(String text) {
        if (activeInstance != null && text != null && !text.isEmpty()) {
            activeInstance.commitSpokenSentence(text);
        }
    }

    public void startVoiceInputFromPermission() {
        if (rootView != null) {
            rootView.post(this::startVoiceInput);
        } else {
            startVoiceInput();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        android.util.Log.d("IndicKeyboard", "IndicKeyboardService onCreate called");
        preferences = new KeyboardPreferences(this);
        currentLanguage = preferences.getCurrentLanguage();
        sharedPreferences = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this);
        sharedPreferences.registerOnSharedPreferenceChangeListener(prefListener);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (activeInstance == this) {
            activeInstance = null;
        }
        stopVoiceInput();
        if (sharedPreferences != null) {
            sharedPreferences.unregisterOnSharedPreferenceChangeListener(prefListener);
        }
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        super.onFinishInputView(finishingInput);
        resetComposingState(true);
        stopVoiceInput();
    }

    @Override
    public void onFinishInput() {
        super.onFinishInput();
        resetComposingState(true);
    }

    @Override
    public void onUpdateSelection(int oldSelStart, int oldSelEnd,
                                  int newSelStart, int newSelEnd,
                                  int candidatesStart, int candidatesEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd);

        if (isInternalSelectionUpdate) {
            return;
        }

        // If composing text is active and the cursor has moved outside the composing region
        if (composingText.length() > 0) {
            if (candidatesStart >= 0 && candidatesEnd >= 0) {
                if (newSelStart < candidatesStart || newSelEnd > candidatesEnd) {
                    resetComposingState(true);
                }
            }
        }
    }

    private void resetComposingState(boolean finishInEditor) {
        if (finishInEditor) {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) {
                ic.finishComposingText();
            }
        }
        composingText.setLength(0);
        currentSuggestions = Collections.emptyList();
        if (candidateStripView != null) {
            candidateStripView.setSuggestions(Collections.emptyList());
        }
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        return true;
    }

    @Override
    public View onCreateInputView() {
        android.util.Log.d("IndicKeyboard", "onCreateInputView called");
        android.content.Context themedContext =
                new androidx.appcompat.view.ContextThemeWrapper(this, R.style.Theme_IndicKeyboard);
        themedContext = com.google.android.material.color.DynamicColors.wrapContextIfAvailable(themedContext);
        android.view.LayoutInflater inflater = android.view.LayoutInflater.from(themedContext);
        rootView = inflater.inflate(R.layout.keyboard_root_view, null);

        candidateStripView = rootView.findViewById(R.id.candidateStripView);
        softKeyboardView = rootView.findViewById(R.id.softKeyboardView);
        emojiKeyboardView = rootView.findViewById(R.id.emojiKeyboardView);
        keyboardContainer = rootView.findViewById(R.id.keyboardContainer);
        keyPreviewOverlay = rootView.findViewById(R.id.tvKeyPreviewOverlay);
        if (softKeyboardView != null && keyPreviewOverlay != null) {
            softKeyboardView.setPreviewOverlayView(keyPreviewOverlay);
        }

        candidateStripView.setVisibility(preferences.isSuggestionStripEnabled() ? View.VISIBLE : View.GONE);
        updateStripLanguages();
        candidateStripView.updateTheme(preferences.getTheme());
        candidateStripView.setOnCandidateClickListener(this);

        // 1. Top-left language toggle listener
        candidateStripView.setOnLanguageToggleListener(() -> {
            toggleLanguage();
        });

        // Quick settings shortcut
        candidateStripView.setOnSettingsClickListener(() -> {
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        });

        // Voice input mic shortcut
        candidateStripView.setOnVoiceClickListener(this::handleVoiceInput);

        softKeyboardView.setOnKeyboardActionListener(this);
        emojiKeyboardView.setOnEmojiSelectedListener(this);

        return rootView;
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);

        resetComposingState(false);

        isPasswordField = false;
        if (info != null) {
            int variation = info.inputType & InputType.TYPE_MASK_VARIATION;
            if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                    || variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
                isPasswordField = true;
            }
        }

        if (candidateStripView != null) {
            candidateStripView.setVisibility((!isPasswordField && preferences.isSuggestionStripEnabled()) ? View.VISIBLE : View.GONE);
            candidateStripView.setSuggestions(Collections.emptyList());
            updateStripLanguages();
            candidateStripView.updateTheme(preferences.getTheme());
        }

        if (softKeyboardView != null) {
            softKeyboardView.resolveThemeColors();

            boolean isNumericInput = false;
            if (info != null) {
                int inputClass = info.inputType & InputType.TYPE_MASK_CLASS;
                if (inputClass == InputType.TYPE_CLASS_NUMBER
                        || inputClass == InputType.TYPE_CLASS_PHONE
                        || inputClass == InputType.TYPE_CLASS_DATETIME) {
                    isNumericInput = true;
                }
                int variation = info.inputType & InputType.TYPE_MASK_VARIATION;
                if (variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
                    isNumericInput = true;
                }
            }

            if (isNumericInput) {
                softKeyboardView.setMode(KeyboardLayoutHelper.MODE_NUMPAD);
            } else {
                softKeyboardView.setMode(KeyboardLayoutHelper.MODE_ALPHA);
            }

            // Check auto-capitalization if enabled
            if (!isNumericInput && preferences.isAutoCapEnabled() && info != null) {
                int caps = info.inputType & InputType.TYPE_MASK_FLAGS;
                boolean shouldCap = (caps & InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) != 0
                        || (caps & InputType.TYPE_TEXT_FLAG_CAP_WORDS) != 0
                        || (caps & InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0;
                softKeyboardView.setShifted(shouldCap);
            } else {
                softKeyboardView.setShifted(false);
            }
        }

        showSoftKeyboard();
    }

    private void updateStripLanguages() {
        if (candidateStripView != null) {
            String active = preferences.getCurrentLanguage();
            String alt = preferences.getAltLanguage();
            candidateStripView.setLanguages(active, alt);
        }
    }

    private void toggleLanguage() {
        currentLanguage = preferences.toggleLanguage();
        updateStripLanguages();
        updateSuggestions();
    }

    @Override
    public void onKey(int primaryCode, KeyboardKey key) {
        if (isVoiceListening) {
            stopVoiceInput();
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;

        switch (primaryCode) {
            case KeyboardKey.CODE_BACKSPACE:
                handleBackspace(ic);
                break;

            case KeyboardKey.CODE_ENTER:
                handleEnter(ic);
                break;

            case KeyboardKey.CODE_SPACE:
                handleSpace(ic);
                break;

            case KeyboardKey.CODE_EMOJI:
                showEmojiKeyboard();
                break;

            case KeyboardKey.CODE_LANG_SWITCH:
                toggleLanguage();
                break;

            default:
                handleCharacter((char) primaryCode, ic);
                break;
        }
    }

    private void handleCharacter(char ch, InputConnection ic) {
        if (isPasswordField) {
            isInternalSelectionUpdate = true;
            ic.commitText(String.valueOf(ch), 1);
            isInternalSelectionUpdate = false;
            return;
        }

        // If it's an alphabetical letter, compose for transliteration or spell suggestion
        if (Character.isLetter(ch)) {
            isInternalSelectionUpdate = true;
            composingText.append(ch);
            ic.setComposingText(composingText.toString(), 1);
            isInternalSelectionUpdate = false;
            updateSuggestions();
        } else {
            // Punctuation, symbols, numbers commit current composing word first
            if (composingText.length() > 0) {
                commitComposingText(ic, false);
            }
            isInternalSelectionUpdate = true;
            ic.commitText(String.valueOf(ch), 1);
            isInternalSelectionUpdate = false;
            if (candidateStripView != null) {
                candidateStripView.setSuggestions(Collections.emptyList());
            }
        }
    }

    private void handleBackspace(InputConnection ic) {
        if (composingText.length() > 0) {
            isInternalSelectionUpdate = true;
            composingText.deleteCharAt(composingText.length() - 1);
            if (composingText.length() > 0) {
                ic.setComposingText(composingText.toString(), 1);
                updateSuggestions();
            } else {
                ic.finishComposingText();
                resetComposingState(false);
            }
            isInternalSelectionUpdate = false;
        } else {
            isInternalSelectionUpdate = true;
            CharSequence selected = ic.getSelectedText(0);
            if (selected != null && selected.length() > 0) {
                ic.commitText("", 1);
                isInternalSelectionUpdate = false;
                return;
            }
            CharSequence before = ic.getTextBeforeCursor(2, 0);
            if (before != null && before.length() == 2 && Character.isSurrogatePair(before.charAt(0), before.charAt(1))) {
                ic.deleteSurroundingText(2, 0);
            } else {
                ic.deleteSurroundingText(1, 0);
            }
            isInternalSelectionUpdate = false;
        }
    }

    private void handleSpace(InputConnection ic) {
        long now = System.currentTimeMillis();
        isInternalSelectionUpdate = true;
        if (composingText.length() > 0) {
            String typed = composingText.toString();
            String toCommit = typed;

            // Suggested word should take ONLY when it completes with correct spelling
            // Single character like 'h' must NEVER auto-complete to a suggested word on space
            if (typed.length() > 1 && preferences.isAutoCorrectEnabled() && !currentSuggestions.isEmpty()) {
                String topChoice = currentSuggestions.get(0);
                if ("EN".equalsIgnoreCase(currentLanguage)) {
                    if (EnglishDictionary.isCorrectWord(typed) || topChoice.equalsIgnoreCase(typed)) {
                        toCommit = topChoice;
                    }
                } else {
                    toCommit = topChoice;
                }
            }

            ic.commitText(toCommit + " ", 1);
            composingText.setLength(0);
            currentSuggestions = Collections.emptyList();
            if (candidateStripView != null) {
                candidateStripView.setSuggestions(Collections.emptyList());
            }
            lastSpaceTime = now;
        } else {
            if (preferences.isDoubleSpacePeriodEnabled() && (now - lastSpaceTime < 500)) {
                CharSequence before = ic.getTextBeforeCursor(1, 0);
                if (before != null && before.length() > 0 && before.charAt(before.length() - 1) == ' ') {
                    ic.deleteSurroundingText(1, 0);
                    ic.commitText(". ", 1);
                    lastSpaceTime = 0;
                    isInternalSelectionUpdate = false;
                    return;
                }
            }
            ic.commitText(" ", 1);
            lastSpaceTime = now;
        }
        isInternalSelectionUpdate = false;
    }

    private void handleEnter(InputConnection ic) {
        if (composingText.length() > 0) {
            commitComposingText(ic, false);
        }
        EditorInfo info = getCurrentInputEditorInfo();
        if (info != null && (info.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0) {
            int action = info.imeOptions & EditorInfo.IME_MASK_ACTION;
            if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                ic.performEditorAction(action);
                return;
            }
        }
        sendKeyChar('\n');
    }

    private String lastCommittedWord = "";

    private void recordCommittedWord(String word) {
        if (isPasswordField || word == null) return;
        String clean = word.trim();
        if (clean.isEmpty()) return;
        if (!lastCommittedWord.isEmpty()) {
            com.amitbharat.keyboard.engine.LocalContextAiEngine.recordWord(this, lastCommittedWord, clean);
        }
        lastCommittedWord = clean;
    }

    private void commitComposingText(InputConnection ic, boolean appendSpace) {
        if (composingText.length() == 0) return;

        String typed = composingText.toString();
        String toCommit = typed;
        if (typed.length() > 1 && !currentSuggestions.isEmpty()) {
            String topChoice = currentSuggestions.get(0);
            if ("EN".equalsIgnoreCase(currentLanguage)) {
                if (EnglishDictionary.isCorrectWord(typed) || topChoice.equalsIgnoreCase(typed) || EnglishDictionary.hasAutocorrect(typed)) {
                    toCommit = topChoice;
                }
            } else {
                toCommit = topChoice;
            }
        }

        isInternalSelectionUpdate = true;
        ic.commitText(appendSpace ? (toCommit + " ") : toCommit, 1);
        recordCommittedWord(toCommit);
        composingText.setLength(0);
        currentSuggestions = appendSpace && !isPasswordField && preferences.isWordSuggestionsEnabled()
                ? com.amitbharat.keyboard.engine.LocalContextAiEngine.predictNextWords(this, lastCommittedWord, currentLanguage)
                : Collections.emptyList();
        if (candidateStripView != null) {
            candidateStripView.setSuggestions(currentSuggestions);
        }
        isInternalSelectionUpdate = false;
    }

    private void updateSuggestions() {
        if (isPasswordField || !preferences.isWordSuggestionsEnabled() || composingText.length() == 0) {
            currentSuggestions = Collections.emptyList();
            if (candidateStripView != null) {
                candidateStripView.setSuggestions(Collections.emptyList());
            }
            return;
        }

        String query = composingText.toString();
        currentSuggestions = com.amitbharat.keyboard.engine.IndicTransliterator.getSuggestions(currentLanguage, query);

        if (candidateStripView != null) {
            candidateStripView.setSuggestions(currentSuggestions);
        }
    }

    @Override
    public void onCandidateClicked(String candidate) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;

        isInternalSelectionUpdate = true;
        ic.commitText(candidate + " ", 1);
        recordCommittedWord(candidate);
        composingText.setLength(0);
        currentSuggestions = !isPasswordField && preferences.isWordSuggestionsEnabled()
                ? com.amitbharat.keyboard.engine.LocalContextAiEngine.predictNextWords(this, lastCommittedWord, currentLanguage)
                : Collections.emptyList();
        if (candidateStripView != null) {
            candidateStripView.setSuggestions(currentSuggestions);
        }
        isInternalSelectionUpdate = false;
    }

    @Override
    public void onText(CharSequence text) {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null && text != null) {
            if (composingText.length() > 0) {
                commitComposingText(ic, false);
            }
            ic.commitText(text, 1);
        }
    }

    @Override
    public void onEmojiSelected(String emoji) {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            if (composingText.length() > 0) {
                commitComposingText(ic, false);
            }
            ic.commitText(emoji, 1);
        }
    }

    @Override
    public void onGifSelected(String title, String content) {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            if (composingText.length() > 0) {
                commitComposingText(ic, false);
            }
            ic.commitText(content + " ", 1);
        }
    }

    @Override
    public void onRealGifSelected(String assetFile, String title) {
        sendGif(assetFile, title);
    }

    public boolean sendGif(String assetFileName, String description) {
        InputConnection ic = getCurrentInputConnection();
        EditorInfo ei = getCurrentInputEditorInfo();
        if (ic == null || ei == null) return false;

        File gifFile = GifLoader.getOrExtractGifFile(this, assetFileName);
        if (gifFile == null || !gifFile.exists()) return false;

        String[] mimeTypes = EditorInfoCompat.getContentMimeTypes(ei);
        boolean gifSupported = false;
        for (String mime : mimeTypes) {
            if (ClipDescription.compareMimeTypes(mime, "image/gif")) {
                gifSupported = true;
                break;
            }
        }

        Uri contentUri = FileProvider.getUriForFile(
                this,
                getPackageName() + ".fileprovider",
                gifFile
        );

        if (gifSupported) {
            InputContentInfoCompat inputContentInfo = new InputContentInfoCompat(
                    contentUri,
                    new ClipDescription(description, new String[]{"image/gif"}),
                    null
            );

            int flags = 0;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                flags |= InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION;
            } else {
                grantUriPermission(ei.packageName, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }

            try {
                return InputConnectionCompat.commitContent(ic, ei, inputContentInfo, flags, null);
            } catch (Exception e) {
                Log.e("IndicKeyboardService", "commitContent failed", e);
            }
        }

        // Fallback: If editor doesn't support commitContent, share via Intent
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("image/gif");
            intent.putExtra(Intent.EXTRA_STREAM, contentUri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (ei.packageName != null) {
                intent.setPackage(ei.packageName);
            }
            startActivity(Intent.createChooser(intent, "Share GIF").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Exception e) {
            Log.e("IndicKeyboardService", "Fallback send failed", e);
        }

        return false;
    }

    @Override
    public void onBackToAlpha() {
        showSoftKeyboard();
    }

    @Override
    public void onBackspace() {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            handleBackspace(ic);
        }
    }

    private int dpToPx(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void showSoftKeyboard() {
        if (keyPreviewOverlay != null) keyPreviewOverlay.setVisibility(View.GONE);
        if (emojiKeyboardView != null) emojiKeyboardView.setVisibility(View.GONE);
        boolean showStrip = preferences.isSuggestionStripEnabled();
        if (candidateStripView != null) {
            candidateStripView.setVisibility(showStrip ? View.VISIBLE : View.GONE);
        }
        if (keyboardContainer != null) {
            ViewGroup.LayoutParams lp = keyboardContainer.getLayoutParams();
            if (lp != null) {
                lp.height = dpToPx(showStrip ? 276 : 320);
                keyboardContainer.setLayoutParams(lp);
            }
        }
        if (softKeyboardView != null) softKeyboardView.setVisibility(View.VISIBLE);
    }

    private void showEmojiKeyboard() {
        if (keyPreviewOverlay != null) keyPreviewOverlay.setVisibility(View.GONE);
        if (candidateStripView != null) candidateStripView.setVisibility(View.GONE);
        if (softKeyboardView != null) softKeyboardView.setVisibility(View.GONE);
        if (keyboardContainer != null) {
            ViewGroup.LayoutParams lp = keyboardContainer.getLayoutParams();
            if (lp != null) {
                lp.height = dpToPx(320);
                keyboardContainer.setLayoutParams(lp);
            }
        }
        if (emojiKeyboardView != null) {
            emojiKeyboardView.updateTheme();
            emojiKeyboardView.setVisibility(View.VISIBLE);
        }
    }

    private void handleVoiceInput() {
        if (isPasswordField) {
            android.widget.Toast.makeText(this, "Voice typing is disabled in password fields", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            android.widget.Toast.makeText(this, "Microphone permission required for voice input", android.widget.Toast.LENGTH_SHORT).show();
            try {
                Intent intent = new Intent(this, VoicePermissionActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Exception e) {
                android.util.Log.e("IndicKeyboard", "Failed to launch voice permission activity", e);
            }
            return;
        }

        if (isVoiceListening) {
            stopVoiceInput();
            return;
        }

        startVoiceInput();
    }

    private SpeechRecognizer resolveSpeechRecognizer() {
        android.content.Context ctx = this;

        // 1. Google Speech Recognition from Google App (com.google.android.googlequicksearchbox)
        ComponentName googleSearchService = new ComponentName(
                "com.google.android.googlequicksearchbox",
                "com.google.android.voicesearch.serviceapi.GoogleRecognitionService");
        try {
            getPackageManager().getServiceInfo(googleSearchService, 0);
            SpeechRecognizer recognizer = SpeechRecognizer.createSpeechRecognizer(ctx, googleSearchService);
            if (recognizer != null) {
                android.util.Log.d("IndicKeyboard", "Using GoogleRecognitionService");
                return recognizer;
            }
        } catch (Exception ignored) {}

        // 2. Default System SpeechRecognizer
        try {
            if (SpeechRecognizer.isRecognitionAvailable(ctx)) {
                SpeechRecognizer recognizer = SpeechRecognizer.createSpeechRecognizer(ctx);
                if (recognizer != null) {
                    android.util.Log.d("IndicKeyboard", "Using default system SpeechRecognizer");
                    return recognizer;
                }
            }
        } catch (Exception ignored) {}

        // 3. Settings configured recognition service
        try {
            String serviceComponent = android.provider.Settings.Secure.getString(
                    getContentResolver(), "voice_recognition_service");
            if (serviceComponent != null && !serviceComponent.isEmpty()) {
                ComponentName comp = ComponentName.unflattenFromString(serviceComponent);
                if (comp != null) {
                    SpeechRecognizer recognizer = SpeechRecognizer.createSpeechRecognizer(ctx, comp);
                    if (recognizer != null) {
                        android.util.Log.d("IndicKeyboard", "Using Settings configured speech recognizer: " + serviceComponent);
                        return recognizer;
                    }
                }
            }
        } catch (Exception ignored) {}

        return null;
    }

    public void launchSystemVoiceFallback() {
        stopVoiceListeningState();
        try {
            Intent intent = new Intent(this, VoiceInputActivity.class);
            intent.putExtra("language", getSpeechLocale(currentLanguage));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            android.util.Log.e("IndicKeyboard", "Failed to launch voice input fallback", e);
            if (candidateStripView != null) {
                candidateStripView.showVoiceStatus("Voice typing unavailable");
            }
        }
    }

    private Intent createSpeechIntent(String speechLocale) {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, speechLocale);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, speechLocale);
        intent.putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", new String[]{speechLocale});
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        intent.putExtra("android.speech.extra.DICTATION_MODE", true);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L);
        return intent;
    }

    private void restartVoiceListening() {
        if (!isVoiceListening) return;
        final int sessionId = voiceSessionId;
        if (rootView != null) {
            rootView.postDelayed(() -> {
                if (isVoiceListening && speechRecognizer != null && sessionId == voiceSessionId) {
                    try {
                        utteranceCommitted = false;
                        hasVoiceComposingText = false;
                        String speechLocale = getSpeechLocale(currentLanguage);
                        speechRecognizer.startListening(createSpeechIntent(speechLocale));
                    } catch (Exception e) {
                        android.util.Log.w("IndicKeyboard", "Failed to restart speech listening", e);
                    }
                }
            }, 150);
        }
    }

    public void startVoiceInput() {
        stopVoiceInput();

        InputConnection currentIc = getCurrentInputConnection();
        if (currentIc != null && composingText.length() > 0) {
            commitComposingText(currentIc, false);
        }

        speechRecognizer = resolveSpeechRecognizer();
        if (speechRecognizer == null) {
            android.util.Log.d("IndicKeyboard", "No speech recognizer found; using system voice fallback");
            launchSystemVoiceFallback();
            return;
        }

        final int sessionId = ++voiceSessionId;
        utteranceCommitted = false;
        hasVoiceComposingText = false;

        try {
            speechRecognizer.setRecognitionListener(new RecognitionListener() {
                @Override
                public void onReadyForSpeech(Bundle params) {
                    if (sessionId != voiceSessionId) return;
                    isVoiceListening = true;
                    if (candidateStripView != null) {
                        candidateStripView.setVoiceListening(true);
                        String langPrompt = "EN".equalsIgnoreCase(currentLanguage)
                                ? "Listening... Speak now"
                                : "सुन रहे हैं... बोलिए";
                        candidateStripView.showVoiceStatus(langPrompt);
                    }
                }

                @Override
                public void onBeginningOfSpeech() {
                }

                @Override
                public void onRmsChanged(float rmsdB) {
                }

                @Override
                public void onBufferReceived(byte[] buffer) {
                }

                @Override
                public void onEndOfSpeech() {
                    if (sessionId != voiceSessionId) return;
                    if (candidateStripView != null) {
                        candidateStripView.showVoiceStatus("Processing...");
                    }
                }

                @Override
                public void onError(int error) {
                    if (sessionId != voiceSessionId) return;
                    android.util.Log.w("IndicKeyboard", "SpeechRecognizer error code: " + error);

                    if (hasVoiceComposingText) {
                        InputConnection ic = getCurrentInputConnection();
                        if (ic != null) {
                            isInternalSelectionUpdate = true;
                            ic.finishComposingText();
                            isInternalSelectionUpdate = false;
                        }
                        hasVoiceComposingText = false;
                    }

                    // If user paused or no speech was heard momentarily in continuous mode, keep listening
                    if (isVoiceListening && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                        restartVoiceListening();
                        return;
                    }

                    // If error is client, insufficient permissions or busy on low Android, fallback gracefully to system dialog
                    if (error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        launchSystemVoiceFallback();
                        return;
                    }

                    String errorMsg;
                    switch (error) {
                        case SpeechRecognizer.ERROR_AUDIO:
                            errorMsg = "Audio recording error";
                            break;
                        case SpeechRecognizer.ERROR_NETWORK:
                        case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                            errorMsg = "Network error";
                            break;
                        case SpeechRecognizer.ERROR_NO_MATCH:
                            errorMsg = "No speech detected";
                            break;
                        case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                            errorMsg = "No speech heard";
                            break;
                        default:
                            errorMsg = "Voice input error (" + error + ")";
                            break;
                    }
                    if (candidateStripView != null) {
                        candidateStripView.showVoiceStatus(errorMsg);
                    }
                    if (rootView != null) {
                        rootView.postDelayed(() -> {
                            if (!isVoiceListening && candidateStripView != null) {
                                candidateStripView.setSuggestions(Collections.emptyList());
                            }
                        }, 2500);
                    }
                    stopVoiceListeningState();
                }

                @Override
                public void onResults(Bundle results) {
                    if (sessionId != voiceSessionId || !isVoiceListening || utteranceCommitted) {
                        return;
                    }
                    utteranceCommitted = true;
                    if (results != null) {
                        ArrayList<String> matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (matches != null && !matches.isEmpty()) {
                            commitSpokenSentence(matches.get(0));
                        }
                    }
                    if (isVoiceListening) {
                        restartVoiceListening();
                    } else {
                        stopVoiceListeningState();
                    }
                }

                @Override
                public void onPartialResults(Bundle partialResults) {
                    if (sessionId != voiceSessionId || !isVoiceListening || utteranceCommitted) {
                        return;
                    }
                    if (partialResults != null) {
                        ArrayList<String> partial = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (partial != null && !partial.isEmpty()) {
                            String text = partial.get(0);
                            if (text != null && !text.isEmpty()) {
                                if (candidateStripView != null) {
                                    candidateStripView.showVoiceStatus(text);
                                }
                                InputConnection ic = getCurrentInputConnection();
                                if (ic != null) {
                                    isInternalSelectionUpdate = true;
                                    ic.setComposingText(text, 1);
                                    hasVoiceComposingText = true;
                                    isInternalSelectionUpdate = false;
                                }
                            }
                        }
                    }
                }

                @Override
                public void onEvent(int eventType, Bundle params) {
                }
            });

            String speechLocale = getSpeechLocale(currentLanguage);
            Intent intent = createSpeechIntent(speechLocale);

            isVoiceListening = true;
            if (candidateStripView != null) {
                candidateStripView.setVoiceListening(true);
                String initPrompt = "EN".equalsIgnoreCase(currentLanguage)
                        ? "Starting English Voice..."
                        : "हिन्दी आवाज़ शुरू हो रही है...";
                candidateStripView.showVoiceStatus(initPrompt);
            }

            speechRecognizer.startListening(intent);
        } catch (Exception e) {
            android.util.Log.e("IndicKeyboard", "Failed to start speech recognition", e);
            if (candidateStripView != null) {
                candidateStripView.showVoiceStatus("Failed to start voice");
            }
            stopVoiceListeningState();
        }
    }

    private String getSpeechLocale(String lang) {
        if ("EN".equalsIgnoreCase(lang)) {
            return "en-IN"; // English
        } else if ("HN".equalsIgnoreCase(lang)) {
            return "hi-IN"; // Hindi
        } else if ("MR".equalsIgnoreCase(lang)) {
            return "mr-IN";
        } else if ("BN".equalsIgnoreCase(lang)) {
            return "bn-IN";
        } else if ("TE".equalsIgnoreCase(lang)) {
            return "te-IN";
        } else if ("TA".equalsIgnoreCase(lang)) {
            return "ta-IN";
        } else if ("GU".equalsIgnoreCase(lang)) {
            return "gu-IN";
        } else if ("KN".equalsIgnoreCase(lang)) {
            return "kn-IN";
        } else if ("ML".equalsIgnoreCase(lang)) {
            return "ml-IN";
        } else if ("PA".equalsIgnoreCase(lang)) {
            return "pa-IN";
        } else if ("UR".equalsIgnoreCase(lang)) {
            return "ur-IN";
        } else {
            return "hi-IN";
        }
    }

    private void commitSpokenSentence(String sentence) {
        if (sentence == null || sentence.trim().isEmpty()) return;
        String lower = sentence.trim().toLowerCase(java.util.Locale.ROOT);
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;

        // Voice commands for direct keyboard control
        if (lower.equals("switch to hindi") || lower.equals("hindi mode")) {
            if (!"HN".equalsIgnoreCase(currentLanguage)) toggleLanguage();
            return;
        } else if (lower.equals("switch to english") || lower.equals("english mode")) {
            if (!"EN".equalsIgnoreCase(currentLanguage)) toggleLanguage();
            return;
        } else if (lower.equals("backspace") || lower.equals("delete word")) {
            handleBackspace(ic);
            return;
        } else if (lower.equals("clear all") || lower.equals("clear text")) {
            ic.deleteSurroundingText(500, 500);
            return;
        } else if (lower.equals("press enter") || lower.equals("send message")) {
            handleEnter(ic);
            return;
        }

        isInternalSelectionUpdate = true;
        ic.beginBatchEdit();
        try {
            if (hasVoiceComposingText) {
                // Replace the live partial speech preview instead of committing it before committing the final sentence
                ic.setComposingText("", 1);
                hasVoiceComposingText = false;
            } else if (composingText.length() > 0) {
                commitComposingText(ic, false);
            } else {
                ic.finishComposingText();
            }
            composingText.setLength(0);

            CharSequence before = ic.getTextBeforeCursor(1, 0);
            StringBuilder sb = new StringBuilder();
            if (before != null && before.length() > 0 && !Character.isWhitespace(before.charAt(before.length() - 1))) {
                sb.append(" ");
            }
            sb.append(sentence.trim()).append(" ");
            ic.commitText(sb.toString(), 1);
        } finally {
            ic.endBatchEdit();
            isInternalSelectionUpdate = false;
        }

        if (candidateStripView != null) {
            candidateStripView.showVoiceStatus(sentence.trim());
        }
    }

    private void stopVoiceInput() {
        voiceSessionId++;
        if (hasVoiceComposingText) {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) {
                isInternalSelectionUpdate = true;
                ic.finishComposingText();
                isInternalSelectionUpdate = false;
            }
            hasVoiceComposingText = false;
        }
        utteranceCommitted = false;
        if (speechRecognizer != null) {
            try {
                speechRecognizer.stopListening();
                speechRecognizer.cancel();
                speechRecognizer.destroy();
            } catch (Exception ignored) {
            }
            speechRecognizer = null;
        }
        stopVoiceListeningState();
    }

    private void stopVoiceListeningState() {
        isVoiceListening = false;
        if (candidateStripView != null) {
            candidateStripView.setVoiceListening(false);
            candidateStripView.setSuggestions(Collections.emptyList());
        }
    }
}
