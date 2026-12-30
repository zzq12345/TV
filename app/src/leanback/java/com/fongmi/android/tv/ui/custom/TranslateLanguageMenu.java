package com.fongmi.android.tv.ui.custom;

import android.content.Context;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.audio.SherpaModelManager;
import com.fongmi.android.tv.setting.AudioTranslationSetting;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;

/**
 * Recognition-language switch on the playback control bar (VOD and
 * live): OK opens the language list, Up/Down cycles in place.
 * Every pick writes the same source-language-pack setting the
 * settings page reads and restarts a running recognition session
 * with the new pack immediately; a pack that is not downloaded
 * yet is marked in the list and prompts to download it.
 */
public final class TranslateLanguageMenu {

    private TranslateLanguageMenu() {
    }

    /** Bottom-bar label, e.g. "語言：英語". */
    public static String label(Context context) {
        return context.getString(R.string.local_speech_language_button, packName(context, AudioTranslationSetting.getSourceLanguagePack()));
    }

    /** Cycle to the previous/next recognition language in place. */
    public static void cycle(PlayerManager player, int direction, Runnable onChanged) {
        List<String> packs = AudioTranslationSetting.SOURCE_LANGUAGE_PACKS;
        int index = packs.indexOf(AudioTranslationSetting.getSourceLanguagePack());
        int next = Math.floorMod(index + direction, packs.size());
        player.switchLocalSpeechLanguagePack(packs.get(next));
        onChanged.run();
    }

    /** Single-choice list of every recognition language. */
    public static void show(Context context, PlayerManager player, Runnable onChanged) {
        List<String> packs = AudioTranslationSetting.SOURCE_LANGUAGE_PACKS;
        CharSequence[] names = packs.stream().map(pack -> {
            String name = packName(context, pack);
            return SherpaModelManager.isInstalled(pack) ? name : context.getString(R.string.local_speech_pack_missing_suffix, name);
        }).toArray(CharSequence[]::new);
        new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.local_speech_choose_source)
                .setSingleChoiceItems(names, packs.indexOf(AudioTranslationSetting.getSourceLanguagePack()), (dialog, which) -> {
                    player.switchLocalSpeechLanguagePack(packs.get(which));
                    onChanged.run();
                    dialog.dismiss();
                })
                .show();
    }

    private static String packName(Context context, String pack) {
        int name = switch (pack) {
            case "zh" -> R.string.local_speech_source_zh;
            case "yue" -> R.string.local_speech_source_yue;
            case "en" -> R.string.local_speech_source_en;
            case "fr" -> R.string.local_speech_source_fr;
            case "es" -> R.string.local_speech_source_es;
            case "ja" -> R.string.local_speech_source_ja;
            case "de" -> R.string.local_speech_source_de;
            case "ko" -> R.string.local_speech_source_ko;
            default -> R.string.local_speech_source_zh_en;
        };
        return context.getString(name);
    }
}
