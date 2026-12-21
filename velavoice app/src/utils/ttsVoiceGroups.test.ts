import assert from 'assert';
import { groupVoicesByLanguage } from './ttsVoiceGroups';
import type { TtsVoice } from './ttsVoiceGroups';

const voice = (name: string, locale: string, quality = 300): TtsVoice => ({
  name,
  locale,
  displayName: `${locale} ${name}`,
  quality,
  latency: 300,
});

// groups by locale tag
const grouped = groupVoicesByLanguage([
  voice('en-us', 'en-US', 300),
  voice('de-de', 'de-DE', 400),
  voice('en-gb', 'en-US', 500),
]);
assert.deepStrictEqual(grouped.map((g) => g.language), ['de-DE', 'en-US']);
assert.deepStrictEqual(grouped[1].voices.map((v) => v.name), ['en-gb', 'en-us']);

// empty input stays empty
assert.deepStrictEqual(groupVoicesByLanguage([]), []);

// missing locale falls into "unknown"
assert.strictEqual(groupVoicesByLanguage([{ name: 'x', locale: '', displayName: 'x' }])[0].language, 'unknown');

console.log('PASS: TTS voice grouping helpers behave correctly');
