import 'package:flutter/material.dart';
import 'package:sidedeck/engine/midi_controller.dart';
import 'package:sidedeck/state/dj_controller.dart';
import 'package:sidedeck/theme/sidedeck_theme.dart';
import 'package:sidedeck/ui/midi_test_page.dart';

/// Android USB + Bluetooth LE MIDI controller setup, FM-1 two-deck preset,
/// and per-action MIDI Learn (e.g. M-VAVE FM-1 running Groove OS while the
/// EP-136 K.O. Sidekick handles mixing and FX).
class MidiSettingsPage extends StatefulWidget {
  const MidiSettingsPage({super.key, required this.dj});

  final DjController dj;

  @override
  State<MidiSettingsPage> createState() => _MidiSettingsPageState();
}

class _MidiSettingsPageState extends State<MidiSettingsPage> {
  String? _connectingAddr;

  @override
  void initState() {
    super.initState();
    widget.dj.addListener(_onChanged);
  }

  void _onChanged() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    widget.dj.removeListener(_onChanged);
    widget.dj.startMidiLearn(null);
    widget.dj.startMidiLearnFm1Base(false);
    widget.dj.stopBleMidiScan();
    super.dispose();
  }

  void _snack(String msg) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(msg)));
  }

  Future<void> _scanBle() async {
    if (widget.dj.midiBleScan.scanning) {
      await widget.dj.stopBleMidiScan();
      return;
    }
    final res = await widget.dj.scanBleMidi();
    if (!mounted) return;
    if (res['permission'] == true) {
      _snack('Allow Nearby devices / Bluetooth permission, then tap Scan again.');
    } else if (res['ok'] != true) {
      _snack('${res['error'] ?? 'Could not start Bluetooth MIDI scan.'}');
    }
  }

  Future<void> _connectBle(String address, {String? name}) async {
    setState(() => _connectingAddr = address);
    final res = await widget.dj.connectBleMidi(address, name: name);
    if (!mounted) return;
    setState(() => _connectingAddr = null);
    if (res['permission'] == true) {
      _snack('Allow Nearby devices / Bluetooth permission, then tap Connect again.');
    } else if (res['ok'] == true) {
      _snack('Connected to ${res['name'] ?? name ?? address}');
    } else {
      _snack('${res['error'] ?? 'Could not connect Bluetooth MIDI.'}');
    }
  }

  static TextStyle get _small => TextStyle(color: SideDeckTheme.muted, fontSize: 12, height: 1.4);

  Widget _sectionHeader(String title) => Padding(
        padding: const EdgeInsets.only(top: 18, bottom: 6),
        child: Text(title, style: const TextStyle(fontWeight: FontWeight.bold, fontSize: 15)),
      );

  Widget _actionRow(MidiAction action) {
    final binding = widget.dj.midiMapping.bindings[action];
    final learning = widget.dj.midiLearnAction == action;
    return ListTile(
      dense: true,
      contentPadding: EdgeInsets.zero,
      title: Text(action.label, style: const TextStyle(fontSize: 14)),
      subtitle: Text(
        learning ? 'Press a key or turn a knob on your controller…' : (binding?.label ?? 'Unassigned'),
        style: TextStyle(
          color: learning ? SideDeckTheme.accentB : SideDeckTheme.muted,
          fontSize: 12,
          fontFeatures: const [FontFeature.tabularFigures()],
        ),
      ),
      trailing: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (binding != null && !learning)
            IconButton(
              tooltip: 'Clear binding',
              icon: Icon(Icons.close, size: 18, color: SideDeckTheme.muted),
              onPressed: () => widget.dj.setMidiBinding(action, null),
            ),
          OutlinedButton(
            style: OutlinedButton.styleFrom(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
              minimumSize: const Size(0, 32),
              side: BorderSide(
                color: learning ? SideDeckTheme.accentB : SideDeckTheme.deckOutline,
              ),
              foregroundColor: learning ? SideDeckTheme.accentB : SideDeckTheme.text,
            ),
            onPressed: () => widget.dj.startMidiLearn(learning ? null : action),
            child: Text(learning ? 'Cancel' : 'Learn', style: const TextStyle(fontSize: 12)),
          ),
        ],
      ),
      onTap: () => widget.dj.startMidiLearn(learning ? null : action),
    );
  }

  @override
  Widget build(BuildContext context) {
    final dj = widget.dj;
    final devices = dj.midiDevices;
    final scan = dj.midiBleScan;
    final bleConnectedAddrs = {
      for (final d in devices)
        if (d.isBle && d.address.isNotEmpty) d.address.toUpperCase(),
    };
    final canReconnectLast = dj.lastBleMidiAddress.isNotEmpty &&
        !bleConnectedAddrs.contains(dj.lastBleMidiAddress.toUpperCase());

    final deckAActions = MidiAction.values.where((a) => a.deck == 0).toList();
    final deckBActions = MidiAction.values.where((a) => a.deck == 1).toList();
    final globalActions = MidiAction.values.where((a) => a.deck == null).toList();

    return Scaffold(
      appBar: AppBar(title: const Text('MIDI controller')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('Enable MIDI deck control'),
            subtitle: Text(
              'Use a Bluetooth LE or USB MIDI controller (such as an M-VAVE FM-1) for '
              'CUE, PLAY, hot cues, loops, sync, and nudge while the EP-136 handles mixing.',
              style: _small,
            ),
            value: dj.midiEnabled,
            onChanged: (v) => dj.setMidiEnabled(v),
          ),
          const Divider(height: 24),
          _sectionHeader('Connected MIDI devices'),
          if (devices.isEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: Text('No MIDI device connected yet.', style: _small),
            )
          else
            for (final d in devices)
              ListTile(
                dense: true,
                contentPadding: EdgeInsets.zero,
                leading: Icon(
                  d.isBle ? Icons.bluetooth_connected : Icons.usb,
                  size: 20,
                  color: SideDeckTheme.playLit,
                ),
                title: Text(d.name),
                subtitle: Text(
                  d.isBle ? 'Bluetooth MIDI' : 'USB MIDI',
                  style: _small,
                ),
                trailing: d.isBle
                    ? TextButton(
                        onPressed: () => dj.disconnectBleMidi(address: d.address),
                        child: const Text('Disconnect'),
                      )
                    : null,
              ),
          const SizedBox(height: 12),
          Text(
            'FM-1 (Groove OS): turn on SETTINGS → BLUETOOTH and pick a MIDI OUT track so '
            'pressing keys sends silent MIDI notes without playing internal synth sounds.',
            style: _small,
          ),
          const SizedBox(height: 10),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              FilledButton.tonalIcon(
                onPressed: _scanBle,
                icon: scan.scanning
                    ? const SizedBox(
                        width: 14,
                        height: 14,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    : const Icon(Icons.bluetooth_searching, size: 18),
                label: Text(scan.scanning ? 'Stop scan' : 'Scan Bluetooth MIDI'),
              ),
              if (canReconnectLast)
                OutlinedButton.icon(
                  onPressed: _connectingAddr == null
                      ? () => _connectBle(dj.lastBleMidiAddress, name: dj.lastBleMidiName)
                      : null,
                  icon: const Icon(Icons.link, size: 18),
                  label: Text(
                    'Reconnect ${dj.lastBleMidiName.isEmpty ? dj.lastBleMidiAddress : dj.lastBleMidiName}',
                  ),
                ),
            ],
          ),
          if (scan.devices.isNotEmpty) ...[
            const SizedBox(height: 10),
            for (final c in scan.devices)
              ListTile(
                dense: true,
                contentPadding: EdgeInsets.zero,
                leading: Icon(
                  Icons.bluetooth,
                  size: 20,
                  color: c.midiUuid ? SideDeckTheme.accentB : SideDeckTheme.muted,
                ),
                title: Text(c.name),
                subtitle: Text(
                  '${c.address}${c.midiUuid ? ' · BLE MIDI' : ''}',
                  style: _small,
                ),
                trailing: bleConnectedAddrs.contains(c.address.toUpperCase())
                    ? Text('Connected', style: TextStyle(color: SideDeckTheme.playLit, fontSize: 12))
                    : _connectingAddr == c.address
                        ? const SizedBox(
                            width: 18,
                            height: 18,
                            child: CircularProgressIndicator(strokeWidth: 2),
                          )
                        : TextButton(
                            onPressed: _connectingAddr == null
                                ? () => _connectBle(c.address, name: c.name)
                                : null,
                            child: const Text('Connect'),
                          ),
              ),
          ],
          const Divider(height: 28),
          _sectionHeader('FM-1 two-deck preset'),
          Text(
            'Mirrored across the FM-1\'s 27 keys (F3–G5) on any MIDI channel: Deck A starts '
            'from the far-left edge going inward and Deck B starts from the far-right edge '
            'coming inward (white = CUE, PLAY, Hot Cues A–D, SYNC; outer 3 black = Loop ‹ / LP / ›; '
            'inner 2 black = Nudge −/+; center black = Open/Close Library). While Library is open, '
            'the center white keys scroll ▲/▼ (hold to fast-scroll), far-left loads Deck A, '
            'far-right loads Deck B, and the 2nd keys switch tabs.',
            style: _small,
          ),
          if (dj.lastMidiMessage != null)
            Padding(
              padding: const EdgeInsets.only(top: 6),
              child: Text(
                'Last received: Ch ${dj.lastMidiMessage!.channel} · '
                '${dj.lastMidiMessage!.isCc ? 'CC ${dj.lastMidiMessage!.d1} = ${dj.lastMidiMessage!.d2}' : '${MidiBinding.noteName(dj.lastMidiMessage!.d1)} (${dj.lastMidiMessage!.d1})'}',
                style: TextStyle(
                  color: SideDeckTheme.accentB,
                  fontSize: 12,
                  fontFeatures: const [FontFeature.tabularFigures()],
                ),
              ),
            ),
          const SizedBox(height: 10),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              FilledButton.tonal(
                onPressed: () => dj.startMidiLearnFm1Base(!dj.midiLearnFm1Base),
                child: Text(
                  dj.midiLearnFm1Base ? 'Press leftmost FM-1 key…' : 'Match leftmost key',
                ),
              ),
              OutlinedButton(
                onPressed: () {
                  dj.applyFm1MidiPreset(baseNote: 41);
                  _snack('Applied FM-1 preset starting at F2 (41).');
                },
                child: const Text('FM-1 @ F2'),
              ),
              OutlinedButton(
                onPressed: () {
                  dj.applyFm1MidiPreset(baseNote: 53);
                  _snack('Applied FM-1 preset starting at F3 (53).');
                },
                child: const Text('FM-1 @ F3 (default)'),
              ),
              OutlinedButton(
                onPressed: () {
                  dj.applyFm1MidiPreset(baseNote: 65);
                  _snack('Applied FM-1 preset starting at F4 (65).');
                },
                child: const Text('FM-1 @ F4'),
              ),
              TextButton(
                onPressed: () {
                  dj.clearMidiBindings();
                  _snack('Cleared all MIDI bindings.');
                },
                child: const Text('Clear all'),
              ),
            ],
          ),
          const Divider(height: 28),
          _sectionHeader('Deck A mappings'),
          for (final a in deckAActions) _actionRow(a),
          const Divider(height: 24),
          _sectionHeader('Deck B mappings'),
          for (final a in deckBActions) _actionRow(a),
          const Divider(height: 24),
          _sectionHeader('Global'),
          for (final a in globalActions) _actionRow(a),
          const Divider(height: 28),
          ListTile(
            contentPadding: EdgeInsets.zero,
            leading: const Icon(Icons.monitor_heart_outlined),
            title: const Text('MIDI monitor (raw messages)'),
            subtitle: Text(
              'See every note and CC message your USB or Bluetooth MIDI device sends.',
              style: _small,
            ),
            trailing: const Icon(Icons.chevron_right),
            onTap: () => Navigator.of(context).push(
              MaterialPageRoute<void>(builder: (_) => const MidiTestPage()),
            ),
          ),
        ],
      ),
    );
  }
}
