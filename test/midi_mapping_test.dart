import 'package:flutter_test/flutter_test.dart';
import 'package:sidedeck/engine/midi_controller.dart';

void main() {
  test('note names format standard MIDI octaves', () {
    expect(MidiBinding.noteName(0), 'C-1');
    expect(MidiBinding.noteName(36), 'C2');
    expect(MidiBinding.noteName(48), 'C3');
    expect(MidiBinding.noteName(60), 'C4');
    expect(MidiBinding.noteName(74), 'D5');
  });

  test('FM-1 preset mirrors 27 F3-G5 keys inward from both edges with center REC', () {
    final map = MidiMapping.fm1Preset(baseNote: 53);
    expect(map.bindings.length, 27);

    // Deck A (left edge -> inward): F3 (53) = CUE, G3 (55) = PLAY, E4 (64) = SYNC
    final cueA = MidiMessage(status: 0x90, channel: 2, d1: 53, d2: 100, raw: '91 35 64');
    expect(map.actionsFor(cueA), [MidiAction.deckACue]);

    final playA = MidiMessage(status: 0x90, channel: 1, d1: 55, d2: 127, raw: '90 37 7F');
    expect(map.actionsFor(playA), [MidiAction.deckAPlay]);

    // Deck B (right edge <- inward): G5 (79) = CUE, F5 (77) = PLAY, A4 (69) = SYNC
    final cueBOff = MidiMessage(status: 0x80, channel: 2, d1: 79, d2: 0, raw: '81 4F 00');
    expect(map.actionsFor(cueBOff), [MidiAction.deckBCue]);

    final playB = MidiMessage(status: 0x90, channel: 16, d1: 77, d2: 90, raw: '9F 4D 5A');
    expect(map.actionsFor(playB), [MidiAction.deckBPlay]);

    final syncB = MidiMessage(status: 0x90, channel: 2, d1: 69, d2: 100, raw: '91 45 64');
    expect(map.actionsFor(syncB), [MidiAction.deckBSync]);

    // Dead-center black key F#4 (66) = Open / close Library
    final lib = MidiMessage(status: 0x90, channel: 3, d1: 66, d2: 100, raw: '92 42 64');
    expect(map.actionsFor(lib), [MidiAction.toggleLibrary]);
  });

  test('withBinding deduplicates bindings and JSON round-trips cleanly', () {
    var map = MidiMapping.empty();
    const b1 = MidiBinding(kind: MidiBindingKind.note, channel: 1, number: 48);
    const b2 = MidiBinding(kind: MidiBindingKind.cc, channel: 2, number: 16);

    map = map.withBinding(MidiAction.deckACue, b1);
    map = map.withBinding(MidiAction.deckAPlay, b1); // steals b1 from cue
    map = map.withBinding(MidiAction.deckBSync, b2);

    expect(map.bindings[MidiAction.deckACue], isNull);
    expect(map.bindings[MidiAction.deckAPlay], b1);
    expect(map.bindings[MidiAction.deckBSync], b2);

    // Channel-specific binding ignores other channels.
    expect(
      map.actionsFor(MidiMessage(status: 0x90, channel: 2, d1: 48, d2: 100, raw: '')),
      isEmpty,
    );
    expect(
      map.actionsFor(MidiMessage(status: 0x90, channel: 1, d1: 48, d2: 100, raw: '')),
      [MidiAction.deckAPlay],
    );
    expect(
      map.actionsFor(MidiMessage(status: 0xB0, channel: 2, d1: 16, d2: 127, raw: '')),
      [MidiAction.deckBSync],
    );

    final restored = MidiMapping.fromJsonString(map.toJsonString());
    expect(restored, isNotNull);
    expect(restored!.bindings, map.bindings);
  });
}
