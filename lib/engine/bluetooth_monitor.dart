import 'dart:io';

import 'package:flutter/services.dart';

class BluetoothOutputInfo {
  const BluetoothOutputInfo({required this.id, required this.name});

  final int id;
  final String name;
}

/// Routes a USB mixer's return (its post-FX stereo mix on USB input ch 1–2)
/// to a paired Bluetooth speaker (BluetoothMonitor.kt). Android only.
class BluetoothMonitor {
  static const _ch = MethodChannel('sidedeck/audio');

  static Map<String, dynamic> _map(Object? raw) =>
      raw is Map ? {for (final e in raw.entries) '${e.key}': e.value} : <String, dynamic>{};

  static Future<BluetoothOutputInfo?> find() async {
    if (!Platform.isAndroid) return null;
    try {
      final raw = await _ch.invokeMethod<Object?>('bluetoothOutputDevice');
      if (raw is! Map) return null;
      final id = (raw['id'] as num?)?.toInt() ?? 0;
      if (id <= 0) return null;
      return BluetoothOutputInfo(id: id, name: '${raw['name'] ?? ''}');
    } catch (_) {
      return null;
    }
  }

  /// `ok`, or `permission: true` when Android has just asked for the mic.
  static Future<Map<String, dynamic>> start({double gainDb = 24.0}) async {
    if (!Platform.isAndroid) {
      return {'ok': false, 'error': 'Bluetooth mixer output is only supported on Android.'};
    }
    try {
      return _map(await _ch.invokeMethod<Object?>('startBluetoothMonitor', {'gainDb': gainDb}));
    } catch (e) {
      return {'ok': false, 'error': '$e'};
    }
  }

  static Future<void> stop() async {
    if (!Platform.isAndroid) return;
    try {
      await _ch.invokeMethod<void>('stopBluetoothMonitor');
    } catch (_) {}
  }

  static Future<void> setGainDb(double gainDb) async {
    if (!Platform.isAndroid) return;
    try {
      await _ch.invokeMethod<void>('setBluetoothMonitorGain', {'gainDb': gainDb});
    } catch (_) {}
  }

  static Future<Map<String, dynamic>> status() async {
    if (!Platform.isAndroid) return {'active': false};
    try {
      return _map(await _ch.invokeMethod<Object?>('bluetoothMonitorStatus'));
    } catch (_) {
      return {'active': false};
    }
  }
}
