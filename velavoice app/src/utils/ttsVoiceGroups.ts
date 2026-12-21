/**
 * Module: src/utils/ttsVoiceGroups
 * Intent: Pure grouping/sorting helpers for the TTS voice picker, kept free of
 *         react-native so they run under plain tsx in the test suite.
 * Public API: TtsVoice, VoiceGroup, groupVoicesByLanguage
 * Maintenance: UI-only concerns stay in SpeakScreen; keep this file pure.
 */

export type TtsVoice = {
  name: string;
  locale: string;
  displayName: string;
  quality?: number;
  latency?: number;
};

export type VoiceGroup = {
  language: string;
  voices: TtsVoice[];
};

/**
 * Groups voices by BCP-47 locale tag, best quality first inside each group,
 * groups sorted alphabetically by tag.
 */
export function groupVoicesByLanguage(voices: TtsVoice[]): VoiceGroup[] {
  const groups = new Map<string, TtsVoice[]>();
  for (const voice of voices) {
    const key = voice.locale || 'unknown';
    const list = groups.get(key) ?? [];
    list.push(voice);
    groups.set(key, list);
  }
  return Array.from(groups.entries())
    .map(([language, list]) => ({
      language,
      voices: [...list].sort(
        (a, b) => (b.quality ?? 0) - (a.quality ?? 0) || a.name.localeCompare(b.name)
      ),
    }))
    .sort((a, b) => a.language.localeCompare(b.language));
}
