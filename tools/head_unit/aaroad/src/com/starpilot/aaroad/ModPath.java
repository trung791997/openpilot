package com.starpilot.aaroad;

// The module apk's path, set in the zygote by Hook.initZygote. A holder with no other statics so that setting it
// does not run MapView's static initialiser (bitmaps, paints) inside zygote.
final class ModPath {
  static volatile String modulePath;

  private ModPath() {}
}
