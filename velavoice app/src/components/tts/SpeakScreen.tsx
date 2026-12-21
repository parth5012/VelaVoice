/**
 * Module: src/components/tts/SpeakScreen
 * Intent: Paste text, pick a local TTS voice, and read it aloud. Voice list and
 *         playback come from the native TtsSpeaker module (SDK vela-tts);
 *         network-requiring voices are never listed.
 * Public API: SpeakScreen
 */
import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  ActivityIndicator,
  NativeModules,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  TouchableOpacity,
  View,
} from 'react-native';
import { sharedScreenStyles } from '../../theme/appStyles';
import { groupVoicesByLanguage } from '../../utils/ttsVoiceGroups';
import type { TtsVoice } from '../../utils/ttsVoiceGroups';

type TtsSpeakerModule = {
  getVoices(): Promise<TtsVoice[]>;
  setVoice(name: string): Promise<boolean>;
  speak(text: string): Promise<boolean>;
  stop(): Promise<boolean>;
  isSpeaking(): Promise<boolean>;
  setRate(rate: number): void;
  setPitch(pitch: number): void;
};

const tts = NativeModules.TtsSpeaker as TtsSpeakerModule | undefined;

const RATES = [0.75, 1, 1.25, 1.5, 2];
const PITCHES = [0.75, 1, 1.25];

function Stepper({
  label,
  value,
  options,
  suffix,
  onChange,
}: {
  label: string;
  value: number;
  options: number[];
  suffix: string;
  onChange: (next: number) => void;
}) {
  const index = Math.max(0, options.indexOf(value));
  return (
    <View style={styles.stepper}>
      <Text style={styles.stepperLabel}>{label}</Text>
      <View style={styles.stepperControls}>
        <TouchableOpacity
          style={styles.stepBtn}
          onPress={() => onChange(options[Math.max(0, index - 1)])}
        >
          <Text style={styles.stepBtnText}>−</Text>
        </TouchableOpacity>
        <Text style={styles.stepValue}>{value}{suffix}</Text>
        <TouchableOpacity
          style={styles.stepBtn}
          onPress={() => onChange(options[Math.min(options.length - 1, index + 1)])}
        >
          <Text style={styles.stepBtnText}>+</Text>
        </TouchableOpacity>
      </View>
    </View>
  );
}

export function SpeakScreen() {
  const [text, setText] = useState('');
  const [voices, setVoices] = useState<TtsVoice[]>([]);
  const [selectedVoice, setSelectedVoice] = useState<string | null>(null);
  const [rate, setRate] = useState(1);
  const [pitch, setPitch] = useState(1);
  const [loading, setLoading] = useState(true);
  const [speaking, setSpeaking] = useState(false);
  const [status, setStatus] = useState('');

  const groups = useMemo(() => groupVoicesByLanguage(voices), [voices]);

  useEffect(() => {
    let alive = true;
    if (!tts) {
      setLoading(false);
      setStatus('TTS bridge not available. Run a native build.');
      return;
    }
    tts
      .getVoices()
      .then((list) => {
        if (!alive) return;
        setVoices(list);
        const first = groupVoicesByLanguage(list)[0]?.voices[0];
        if (first) {
          setSelectedVoice(first.name);
          tts.setVoice(first.name);
        } else {
          setStatus('No offline voices are installed on this device.');
        }
      })
      .catch((e: any) => {
        if (alive) setStatus(`Could not load voices: ${String(e?.message ?? e)}`);
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, []);

  useEffect(() => {
    tts?.setRate(rate);
  }, [rate]);

  useEffect(() => {
    tts?.setPitch(pitch);
  }, [pitch]);

  // Flip the button back when the native queue drains.
  useEffect(() => {
    if (!speaking) return;
    const id = setInterval(async () => {
      const active = await tts?.isSpeaking();
      if (!active) {
        setSpeaking(false);
        setStatus('');
      }
    }, 600);
    return () => clearInterval(id);
  }, [speaking]);

  // Stop audio when the screen unmounts.
  useEffect(() => () => { tts?.stop(); }, []);

  const selectVoice = useCallback((name: string) => {
    setSelectedVoice(name);
    tts?.setVoice(name);
  }, []);

  const toggleSpeak = useCallback(async () => {
    if (!tts) return;
    if (speaking) {
      await tts.stop();
      setSpeaking(false);
      return;
    }
    const trimmed = text.trim();
    if (!trimmed) {
      setStatus('Paste or type text first.');
      return;
    }
    const queued = await tts.speak(trimmed);
    setSpeaking(queued);
    setStatus(queued ? 'Speaking…' : 'Nothing to speak.');
  }, [speaking, text]);

  return (
    <View style={[sharedScreenStyles.tabContent, styles.screen]}>
      <Text style={sharedScreenStyles.hubTitle}>Speak</Text>
      <Text style={sharedScreenStyles.studioSubtitle}>
        Local text-to-speech · pick a voice
      </Text>

      <TextInput
        style={styles.textInput}
        multiline
        placeholder="Paste text here (long-press → Paste)…"
        placeholderTextColor="#5c6b68"
        value={text}
        onChangeText={setText}
        textAlignVertical="top"
      />

      <Text style={styles.sectionLabel}>Voice</Text>
      {loading ? (
        <ActivityIndicator color="#62f9ee" style={styles.loader} />
      ) : (
        <ScrollView style={styles.voiceList} nestedScrollEnabled>
          {groups.map((group) => (
            <View key={group.language}>
              <Text style={styles.groupLabel}>{group.language}</Text>
              {group.voices.map((voice) => {
                const active = voice.name === selectedVoice;
                return (
                  <TouchableOpacity
                    key={voice.name}
                    style={[styles.voiceRow, active && styles.voiceRowActive]}
                    onPress={() => selectVoice(voice.name)}
                  >
                    <Text style={[styles.voiceText, active && styles.voiceTextActive]}>
                      {voice.displayName}
                    </Text>
                    {active && <Text style={styles.voiceCheck}>✓</Text>}
                  </TouchableOpacity>
                );
              })}
            </View>
          ))}
        </ScrollView>
      )}

      <View style={styles.stepperRow}>
        <Stepper label="Speed" value={rate} options={RATES} suffix="×" onChange={setRate} />
        <Stepper label="Pitch" value={pitch} options={PITCHES} suffix="×" onChange={setPitch} />
      </View>

      <TouchableOpacity
        style={[styles.speakBtn, speaking && styles.stopBtn]}
        onPress={toggleSpeak}
      >
        <Text style={styles.speakBtnText}>{speaking ? '⏹ Stop' : '▶ Speak'}</Text>
      </TouchableOpacity>

      {status ? <Text style={styles.status}>{status}</Text> : null}
    </View>
  );
}

const styles = StyleSheet.create({
  screen: {
    paddingBottom: 10,
  },
  textInput: {
    minHeight: 120,
    maxHeight: 180,
    backgroundColor: '#1a2120',
    borderWidth: 1,
    borderColor: '#3c4948',
    borderRadius: 10,
    padding: 12,
    color: '#dde4e2',
    fontSize: 14,
    lineHeight: 20,
  },
  sectionLabel: {
    marginTop: 16,
    marginBottom: 8,
    color: '#859491',
    fontSize: 12,
    fontWeight: 'bold',
    letterSpacing: 1,
    textTransform: 'uppercase',
  },
  loader: {
    marginVertical: 14,
    alignSelf: 'flex-start',
  },
  voiceList: {
    maxHeight: 170,
    backgroundColor: '#161d1c',
    borderWidth: 1,
    borderColor: '#3c4948',
    borderRadius: 10,
    paddingHorizontal: 10,
  },
  groupLabel: {
    marginTop: 10,
    marginBottom: 4,
    color: '#62f9ee',
    fontSize: 11,
    fontWeight: 'bold',
  },
  voiceRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingVertical: 8,
    paddingHorizontal: 8,
    borderRadius: 8,
  },
  voiceRowActive: {
    backgroundColor: '#12312e',
  },
  voiceText: {
    color: '#dde4e2',
    fontSize: 13,
  },
  voiceTextActive: {
    color: '#62f9ee',
    fontWeight: 'bold',
  },
  voiceCheck: {
    color: '#62f9ee',
    fontSize: 14,
  },
  stepperRow: {
    flexDirection: 'row',
    marginTop: 14,
    gap: 12,
  },
  stepper: {
    flex: 1,
    backgroundColor: '#1a2120',
    borderRadius: 10,
    borderWidth: 1,
    borderColor: '#3c4948',
    padding: 10,
  },
  stepperLabel: {
    color: '#859491',
    fontSize: 11,
    marginBottom: 6,
    textTransform: 'uppercase',
    letterSpacing: 1,
  },
  stepperControls: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  stepBtn: {
    width: 30,
    height: 30,
    borderRadius: 15,
    backgroundColor: '#161d1c',
    borderWidth: 1,
    borderColor: '#3c4948',
    alignItems: 'center',
    justifyContent: 'center',
  },
  stepBtnText: {
    color: '#62f9ee',
    fontSize: 18,
    lineHeight: 20,
  },
  stepValue: {
    color: '#ffffff',
    fontSize: 14,
    fontWeight: 'bold',
  },
  speakBtn: {
    marginTop: 16,
    backgroundColor: '#62f9ee',
    borderRadius: 10,
    paddingVertical: 14,
    alignItems: 'center',
  },
  stopBtn: {
    backgroundColor: '#f38ba8',
  },
  speakBtnText: {
    color: '#003734',
    fontSize: 16,
    fontWeight: 'bold',
  },
  status: {
    marginTop: 10,
    color: '#859491',
    fontSize: 12,
    textAlign: 'center',
  },
});
