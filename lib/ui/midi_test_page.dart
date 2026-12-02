import 'dart:async';

import 'package:flutter/material.dart';
import 'package:sidedeck/engine/midi_controller.dart';
import 'package:sidedeck/theme/sidedeck_theme.dart';

/// Raw MIDI monitor: shows every message received from any connected USB or
/// Bluetooth LE MIDI device via [MidiService].
class MidiTestPage extends StatefulWidget {
  const MidiTestPage({super.key});

  @override
  State<MidiTestPage> createState() => _MidiTestPageState();
}

class _MidiMsg {
  _MidiMsg(this.msg);

  final MidiMessage msg;

  int get status => msg.status;
  int get channel => msg.channel;
  int get d1 => msg.d1;
  int get d2 => msg.d2;
  String get raw => msg.raw;
  String get device => msg.device;
  DateTime get time => msg.time;

  /// One row per control: channel + message type + controller/note number.
  String get key => status == 0xE0 ? '$channel/$status' : '$channel/$status/$d1';

  /// Pitch bend is 14-bit; everything else shows its second data byte.
  int get value => status == 0xE0 ? (d2 << 7) | d1 : (status == 0xC0 || status == 0xD0 ? d1 : d2);

  String get kind => switch (status) {
        0x80 => 'note off ${MidiBinding.noteName(d1)} ($d1)',
        0x90 => d2 == 0
            ? 'note off ${MidiBinding.noteName(d1)} ($d1)'
            : 'note on ${MidiBinding.noteName(d1)} ($d1)',
        0xA0 => 'aftertouch $d1',
        0xB0 => 'CC $d1',
        0xC0 => 'program',
        0xD0 => 'pressure',
        0xE0 => 'pitch bend',
        _ => 'status ${status.toRadixString(16)}',
      };
}

class _ControlStats {
  _ControlStats(_MidiMsg m) : last = m, min = m.value, max = m.value;

  _MidiMsg last;
  int min;
  int max;
  int count = 1;
  final values = <int>{};

  void add(_MidiMsg m) {
    last = m;
    count++;
    if (m.value < min) min = m.value;
    if (m.value > max) max = m.value;
    if (values.length < 8) values.add(m.value);
  }
}

class _MidiTestPageState extends State<MidiTestPage> {
  static const _maxLog = 300;

  StreamSubscription<MidiMessage>? _msgSub;
  StreamSubscription<List<MidiDeviceEntry>>? _devSub;
  StreamSubscription<String>? _errSub;
  List<MidiDeviceEntry> _devices = const [];
  String? _error;
  final _log = <_MidiMsg>[];
  final _controls = <String, _ControlStats>{};
  final _order = <String>[]; // first-seen order, newest first

  @override
  void initState() {
    super.initState();
    final svc = MidiService.instance;
    _devices = svc.currentDevices;
    _devSub = svc.devicesStream.listen((devs) {
      if (mounted) setState(() => _devices = devs);
    });
    _errSub = svc.errors.listen((e) {
      if (mounted) setState(() => _error = e);
    });
    _msgSub = svc.messages.listen((raw) {
      if (!mounted) return;
      final m = _MidiMsg(raw);
      setState(() {
        _log.insert(0, m);
        if (_log.length > _maxLog) _log.removeLast();
        final s = _controls[m.key];
        if (s == null) {
          _controls[m.key] = _ControlStats(m);
          _order.insert(0, m.key);
        } else {
          s.add(m);
        }
      });
    });
  }

  void _clear() => setState(() {
        _log.clear();
        _controls.clear();
        _order.clear();
      });

  @override
  void dispose() {
    _msgSub?.cancel();
    _devSub?.cancel();
    _errSub?.cancel();
    super.dispose();
  }

  static TextStyle get _small => TextStyle(color: SideDeckTheme.muted, fontSize: 12, height: 1.4);
  static const _mono = TextStyle(fontFeatures: [FontFeature.tabularFigures()], fontSize: 13);

  String _clock(DateTime t) =>
      '${t.hour.toString().padLeft(2, '0')}:${t.minute.toString().padLeft(2, '0')}:'
      '${t.second.toString().padLeft(2, '0')}.${(t.millisecond ~/ 10).toString().padLeft(2, '0')}';

  Widget _controlRow(_ControlStats s) {
    final m = s.last;
    final range = s.min == s.max ? '${s.min}' : '${s.min}–${s.max}';
    final seen = s.values.length <= 6 ? '  seen ${(s.values.toList()..sort()).join(', ')}' : '';
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(width: 156, child: Text('ch ${m.channel} · ${m.kind}', style: _mono)),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                if (m.device.isNotEmpty) Text(m.device, style: _small),
                Text('now ${m.value}  range $range  ×${s.count}$seen', style: _small),
              ],
            ),
          ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final connected = _devices.isNotEmpty;
    final status = _error != null
        ? _error!
        : connected
            ? 'Listening to ${_devices.map((d) => '${d.name} (${d.transport.toUpperCase()})').join(', ')}'
            : 'No MIDI device connected. Connect over Bluetooth MIDI or plug in via USB.';

    return Scaffold(
      appBar: AppBar(
        title: const Text('MIDI monitor'),
        actions: [
          IconButton(
            tooltip: 'Clear',
            icon: const Icon(Icons.delete_sweep_outlined),
            onPressed: _log.isEmpty ? null : _clear,
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Row(
            children: [
              Icon(
                connected ? Icons.piano : Icons.piano_off_outlined,
                size: 18,
                color: connected ? SideDeckTheme.playLit : SideDeckTheme.muted,
              ),
              const SizedBox(width: 8),
              Expanded(child: Text(status)),
            ],
          ),
          const SizedBox(height: 8),
          Text(
            'Press keys and turn knobs on your controller to inspect the exact MIDI channel, '
            'note, and CC numbers it sends.',
            style: _small,
          ),
          const Divider(height: 28),
          Text('Controls (${_order.length})', style: const TextStyle(fontWeight: FontWeight.bold)),
          const SizedBox(height: 4),
          if (_order.isEmpty)
            Text('Nothing received yet.', style: _small)
          else
            for (final k in _order) _controlRow(_controls[k]!),
          const Divider(height: 28),
          const Text('Recent messages', style: TextStyle(fontWeight: FontWeight.bold)),
          const SizedBox(height: 4),
          for (final m in _log.take(60))
            Text(
              '${_clock(m.time)}  ${m.raw.padRight(9)}  ch ${m.channel} ${m.kind} = ${m.value}',
              style: _mono.copyWith(fontFamily: 'monospace', fontSize: 12),
            ),
        ],
      ),
    );
  }
}
