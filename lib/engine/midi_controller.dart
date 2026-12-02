import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';

class MidiDeviceEntry {
  const MidiDeviceEntry({
    required this.id,
    required this.name,
    required this.transport,
    this.address = '',
  });

  final int id;
  final String name;
  /// `'usb'` or `'ble'`.
  final String transport;
  final String address;

  bool get isBle => transport == 'ble';
}

class BleMidiCandidate {
  const BleMidiCandidate({
    required this.address,
    required this.name,
    required this.midiUuid,
  });

  final String address;
  final String name;
  final bool midiUuid;
}

class BleScanState {
  const BleScanState({required this.scanning, required this.devices});

  final bool scanning;
  final List<BleMidiCandidate> devices;
}

class MidiMessage {
  MidiMessage({
    required this.status,
    required this.channel,
    required this.d1,
    required this.d2,
    required this.raw,
    this.device = '',
    DateTime? time,
  }) : time = time ?? DateTime.now();

  final int status;
  final int channel; // 1..16
  final int d1;
  final int d2;
  final String raw;
  final String device;
  final DateTime time;

  bool get isNoteOn => status == 0x90 && d2 > 0;
  bool get isNoteOff => status == 0x80 || (status == 0x90 && d2 == 0);
  bool get isCc => status == 0xB0;
}

enum MidiBindingKind { note, cc }

class MidiBinding {
  const MidiBinding({
    required this.kind,
    required this.channel,
    required this.number,
  });

  final MidiBindingKind kind;
  /// `0` matches any MIDI channel (1..16); otherwise exact channel 1..16.
  final int channel;
  /// MIDI note or CC number (0..127).
  final int number;

  static const _noteNames = ['C', 'C#', 'D', 'D#', 'E', 'F', 'F#', 'G', 'G#', 'A', 'A#', 'B'];

  static String noteName(int note) {
    final n = note.clamp(0, 127);
    final oct = (n ~/ 12) - 1;
    return '${_noteNames[n % 12]}$oct';
  }

  String get label {
    final ch = channel == 0 ? 'Any' : 'Ch $channel';
    return switch (kind) {
      MidiBindingKind.note => '$ch · ${noteName(number)} ($number)',
      MidiBindingKind.cc => '$ch · CC $number',
    };
  }

  bool matches(MidiMessage msg) {
    if (channel != 0 && channel != msg.channel) return false;
    return switch (kind) {
      MidiBindingKind.note => (msg.status == 0x90 || msg.status == 0x80) && msg.d1 == number,
      MidiBindingKind.cc => msg.status == 0xB0 && msg.d1 == number,
    };
  }

  Map<String, dynamic> toJson() => {
        'k': kind.name,
        'c': channel,
        'n': number,
      };

  static MidiBinding? fromJson(Object? raw) {
    if (raw is! Map) return null;
    final k = raw['k'] == 'cc' ? MidiBindingKind.cc : MidiBindingKind.note;
    final c = (raw['c'] as num?)?.toInt();
    final n = (raw['n'] as num?)?.toInt();
    if (c == null || n == null || c < 0 || c > 16 || n < 0 || n > 127) return null;
    return MidiBinding(kind: k, channel: c, number: n);
  }

  @override
  bool operator ==(Object other) =>
      other is MidiBinding &&
      other.kind == kind &&
      other.channel == channel &&
      other.number == number;

  @override
  int get hashCode => Object.hash(kind, channel, number);
}

enum MidiAction {
  deckACue(0, 'CUE (hold to preview)', isHold: true),
  deckAPlay(0, 'PLAY / PAUSE'),
  deckAHotCueA(0, 'Hot cue A'),
  deckAHotCueB(0, 'Hot cue B'),
  deckAHotCueC(0, 'Hot cue C'),
  deckAHotCueD(0, 'Hot cue D'),
  deckASync(0, 'SYNC'),
  deckALoopToggle(0, 'LOOP on / off'),
  deckALoopHalf(0, 'Loop halve (‹)'),
  deckALoopDouble(0, 'Loop double (›)'),
  deckAJumpBack(0, 'Beat jump back (◀◀)'),
  deckAJumpForward(0, 'Beat jump forward (▶▶)'),
  deckANudgeSlow(0, 'Nudge − (hold / jog)', isHold: true),
  deckANudgeFast(0, 'Nudge + (hold / jog)', isHold: true),
  deckABpmDown(0, 'BPM −0.1'),
  deckABpmUp(0, 'BPM +0.1'),

  deckBCue(1, 'CUE (hold to preview)', isHold: true),
  deckBPlay(1, 'PLAY / PAUSE'),
  deckBHotCueA(1, 'Hot cue A'),
  deckBHotCueB(1, 'Hot cue B'),
  deckBHotCueC(1, 'Hot cue C'),
  deckBHotCueD(1, 'Hot cue D'),
  deckBSync(1, 'SYNC'),
  deckBLoopToggle(1, 'LOOP on / off'),
  deckBLoopHalf(1, 'Loop halve (‹)'),
  deckBLoopDouble(1, 'Loop double (›)'),
  deckBJumpBack(1, 'Beat jump back (◀◀)'),
  deckBJumpForward(1, 'Beat jump forward (▶▶)'),
  deckBNudgeSlow(1, 'Nudge − (hold / jog)', isHold: true),
  deckBNudgeFast(1, 'Nudge + (hold / jog)', isHold: true),
  deckBBpmDown(1, 'BPM −0.1'),
  deckBBpmUp(1, 'BPM +0.1'),

  toggleLibrary(null, 'Open / close library'),
  toggleRec(null, 'REC (record USB mix)');

  const MidiAction(this.deck, this.label, {this.isHold = false});

  /// `0` = Deck A, `1` = Deck B, `null` = Global.
  final int? deck;
  final String label;
  final bool isHold;

  String get fullLabel => switch (deck) {
        0 => 'Deck A · $label',
        1 => 'Deck B · $label',
        _ => label,
      };
}

class MidiMapping {
  MidiMapping(Map<MidiAction, MidiBinding> bindings) : bindings = Map.unmodifiable(bindings);

  final Map<MidiAction, MidiBinding> bindings;

  static MidiMapping empty() => MidiMapping(const {});

  /// M-VAVE FM-1 mirrored two-deck layout across its 27-key keyboard (F3..G5, notes 53..79).
  ///
  /// Both decks mirror inward from the outer edges, meeting at a 3-key center divider:
  ///  - Deck A (left edge → inward, F3..E4, offsets 0..11):
  ///      White (+0,+2,+4,+6,+7,+9,+11): CUE, PLAY, Hot Cues A–D, SYNC
  ///      Black (+1,+3,+5): Loop ‹ / LOOP / ›   |   (+8,+10): Nudge − / +
  ///  - Center divider (F4, F#4, G4, offsets 12..14):
  ///      +12 = Deck A Beat Jump ▶▶ (or Scroll ▲ in Library)
  ///      +13 (black) = Open / close Library
  ///      +14 = Deck B Beat Jump ▶▶ (or Scroll ▼ in Library)
  ///  - Deck B (right edge ← inward, G5..A4, offsets 26..15):
  ///      White (+26,+24,+23,+21,+19,+18,+16): CUE, PLAY, Hot Cues A–D, SYNC
  ///      Black (+20,+22,+25): Loop ‹ / LOOP / ›   |   (+15,+17): Nudge − / +
  ///
  /// Channel defaults to `0` (any channel) so any Groove OS `MIDI OUT` track works immediately.
  static MidiMapping fm1Preset({int baseNote = 53, int channel = 0}) {
    MidiBinding note(int offset) => MidiBinding(
          kind: MidiBindingKind.note,
          channel: channel,
          number: (baseNote + offset).clamp(0, 127),
        );
    return MidiMapping({
      // Deck A (left edge going inward: F3..E4)
      MidiAction.deckACue: note(0), // F3 (white, 1st from left)
      MidiAction.deckALoopHalf: note(1), // F#3 (black)
      MidiAction.deckAPlay: note(2), // G3 (white, 2nd from left)
      MidiAction.deckALoopToggle: note(3), // G#3 (black)
      MidiAction.deckAHotCueA: note(4), // A3 (white, 3rd from left)
      MidiAction.deckALoopDouble: note(5), // A#3 (black)
      MidiAction.deckAHotCueB: note(6), // B3 (white, 4th from left)
      MidiAction.deckAHotCueC: note(7), // C4 (white, 5th from left)
      MidiAction.deckANudgeSlow: note(8), // C#4 (black)
      MidiAction.deckAHotCueD: note(9), // D4 (white, 6th from left)
      MidiAction.deckANudgeFast: note(10), // D#4 (black)
      MidiAction.deckASync: note(11), // E4 (white, 7th from left)
      // Center 3 keys (F4, F#4, G4)
      MidiAction.deckAJumpForward: note(12), // F4 (white, center-left)
      MidiAction.toggleLibrary: note(13), // F#4 (black, dead center)
      MidiAction.deckBJumpForward: note(14), // G4 (white, center-right)
      // Deck B (right edge coming inward: G5..A4)
      MidiAction.deckBNudgeSlow: note(15), // G#4 (black)
      MidiAction.deckBSync: note(16), // A4 (white, 7th from right)
      MidiAction.deckBNudgeFast: note(17), // A#4 (black)
      MidiAction.deckBHotCueD: note(18), // B4 (white, 6th from right)
      MidiAction.deckBHotCueC: note(19), // C5 (white, 5th from right)
      MidiAction.deckBLoopHalf: note(20), // C#5 (black)
      MidiAction.deckBHotCueB: note(21), // D5 (white, 4th from right)
      MidiAction.deckBLoopToggle: note(22), // D#5 (black)
      MidiAction.deckBHotCueA: note(23), // E5 (white, 3rd from right)
      MidiAction.deckBPlay: note(24), // F5 (white, 2nd from right)
      MidiAction.deckBLoopDouble: note(25), // F#5 (black)
      MidiAction.deckBCue: note(26), // G5 (white, 1st from right)
    });
  }

  MidiMapping withBinding(MidiAction action, MidiBinding? binding) {
    final next = Map<MidiAction, MidiBinding>.of(bindings);
    if (binding == null) {
      next.remove(action);
    } else {
      // Remove any duplicate binding on another action so one key triggers one control.
      next.removeWhere((_, b) => b == binding);
      next[action] = binding;
    }
    return MidiMapping(next);
  }

  List<MidiAction> actionsFor(MidiMessage msg) {
    final out = <MidiAction>[];
    for (final e in bindings.entries) {
      if (e.value.matches(msg)) out.add(e.key);
    }
    return out;
  }

  String toJsonString() {
    final map = <String, dynamic>{
      for (final e in bindings.entries) e.key.name: e.value.toJson(),
    };
    return jsonEncode(map);
  }

  static MidiMapping? fromJsonString(String? raw) {
    if (raw == null || raw.isEmpty) return null;
    try {
      final decoded = jsonDecode(raw);
      if (decoded is! Map) return null;
      final out = <MidiAction, MidiBinding>{};
      for (final action in MidiAction.values) {
        final b = MidiBinding.fromJson(decoded[action.name]);
        if (b != null) out[action] = b;
      }
      return MidiMapping(out);
    } catch (_) {
      return null;
    }
  }
}

/// Shared Dart bridge to Android's [MidiHub] (USB + BLE MIDI).
///
/// Fans out a single native EventChannel stream to broadcast Dart streams so
/// live deck control, MIDI Learn, and the raw MIDI inspector coexist cleanly.
class MidiService {
  MidiService._();

  static final MidiService instance = MidiService._();

  static const _events = EventChannel('sidedeck/midi');
  static const _ctrl = MethodChannel('sidedeck/midi_ctrl');

  StreamSubscription<dynamic>? _sub;
  final _messages = StreamController<MidiMessage>.broadcast();
  final _devices = StreamController<List<MidiDeviceEntry>>.broadcast();
  final _bleScan = StreamController<BleScanState>.broadcast();
  final _errors = StreamController<String>.broadcast();

  List<MidiDeviceEntry> currentDevices = const [];
  BleScanState currentBleScan = const BleScanState(scanning: false, devices: []);

  Stream<MidiMessage> get messages {
    _ensureStarted();
    return _messages.stream;
  }

  Stream<List<MidiDeviceEntry>> get devicesStream {
    _ensureStarted();
    return _devices.stream;
  }

  Stream<BleScanState> get bleScanStream {
    _ensureStarted();
    return _bleScan.stream;
  }

  Stream<String> get errors {
    _ensureStarted();
    return _errors.stream;
  }

  void ensureStarted() => _ensureStarted();

  void _ensureStarted() {
    if (!Platform.isAndroid || _sub != null) return;
    _sub = _events.receiveBroadcastStream().listen(
      _onEvent,
      onError: (Object e) => _errors.add('$e'),
    );
  }

  void _onEvent(dynamic raw) {
    if (raw is! Map) return;
    switch (raw['event']) {
      case 'devices':
        final list = (raw['devices'] as List? ?? const [])
            .whereType<Map>()
            .map(
              (m) => MidiDeviceEntry(
                id: (m['id'] as num?)?.toInt() ?? 0,
                name: '${m['name'] ?? ''}',
                transport: '${m['transport'] ?? 'usb'}',
                address: '${m['address'] ?? ''}',
              ),
            )
            .toList(growable: false);
        currentDevices = list;
        _devices.add(list);
      case 'ble_scan':
        final list = (raw['devices'] as List? ?? const [])
            .whereType<Map>()
            .map(
              (m) => BleMidiCandidate(
                address: '${m['address'] ?? ''}',
                name: '${m['name'] ?? ''}',
                midiUuid: m['midiUuid'] == true,
              ),
            )
            .toList(growable: false);
        currentBleScan = BleScanState(scanning: raw['scanning'] == true, devices: list);
        _bleScan.add(currentBleScan);
      case 'msg':
        _messages.add(
          MidiMessage(
            status: (raw['status'] as num).toInt(),
            channel: (raw['channel'] as num).toInt(),
            d1: (raw['d1'] as num).toInt(),
            d2: (raw['d2'] as num).toInt(),
            raw: '${raw['raw'] ?? ''}',
            device: '${raw['device'] ?? ''}',
          ),
        );
      case 'error':
        _errors.add('${raw['error'] ?? 'MIDI error'}');
    }
  }

  static Map<String, dynamic> _map(Object? raw) =>
      raw is Map ? {for (final e in raw.entries) '${e.key}': e.value} : <String, dynamic>{};

  Future<Map<String, dynamic>> scanBleMidi() async {
    if (!Platform.isAndroid) {
      return {'ok': false, 'error': 'Bluetooth MIDI is only supported on Android.'};
    }
    _ensureStarted();
    try {
      return _map(await _ctrl.invokeMethod<Object?>('scanBleMidi'));
    } catch (e) {
      return {'ok': false, 'error': '$e'};
    }
  }

  Future<void> stopBleMidiScan() async {
    if (!Platform.isAndroid) return;
    try {
      await _ctrl.invokeMethod<void>('stopBleMidiScan');
    } catch (_) {}
  }

  Future<Map<String, dynamic>> connectBleMidi(String address) async {
    if (!Platform.isAndroid) {
      return {'ok': false, 'error': 'Bluetooth MIDI is only supported on Android.'};
    }
    _ensureStarted();
    try {
      return _map(await _ctrl.invokeMethod<Object?>('connectBleMidi', {'address': address}));
    } catch (e) {
      return {'ok': false, 'error': '$e'};
    }
  }

  Future<void> disconnectBleMidi({String address = ''}) async {
    if (!Platform.isAndroid) return;
    try {
      await _ctrl.invokeMethod<void>('disconnectBleMidi', {'address': address});
    } catch (_) {}
  }
}
