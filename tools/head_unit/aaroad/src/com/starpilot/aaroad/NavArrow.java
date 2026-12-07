package com.starpilot.aaroad;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// The turn card's arrow: the same picture the StarPilot Auto car screen draws for the same maneuver.
// build.sh copies the car screen's arrows (openpilot/starpilot/ui/assets/navigation, the files its
// navigation-assets.json lists) into the apk under assets/nav/, and Turn.icon is navigation_icons.icon_name in
// Java, so both screens pick the same file.
final class NavArrow {
  static final String DIR = "assets/nav/";

  private static Set<String> have;
  // the arrows already read, scaled, by file name and size: the turn card asks for its own and the following
  // maneuver's every redraw. A missing one is kept as null so a failed read is tried (and logged) once. Few: it is cleared at 6.
  private static final java.util.HashMap<String, Bitmap> cache = new java.util.HashMap<String, Bitmap>();

  // The arrow for a maneuver, read from the module apk the first time it is asked for; the last few are kept, scaled once to px square (the card draws it at 1:1 instead of
  // scaling the 200 px file down on every frame). null if the apk has no arrows (an older build) or on any error.
  static synchronized Bitmap get(String type, String modifier, int px) {
    String path = ModPath.modulePath;
    if (path == null) return null;
    ZipFile zip = null;
    String n = null;
    try {
      if (have == null) {
        have = new HashSet<String>();
        zip = new ZipFile(path);
        for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
          String entry = e.nextElement().getName();
          if (entry.startsWith(DIR) && entry.toLowerCase(Locale.US).endsWith(".png")) have.add(entry.substring(DIR.length()));
        }
        if (have.isEmpty()) Xlog.log("aaroad: no turn arrows in the module apk");
      }
      if (have.isEmpty()) return null;
      n = Turn.nearest(type, modifier, have);
      String key = n + "@" + px;
      if (cache.containsKey(key)) return cache.get(key);
      if (zip == null) zip = new ZipFile(path);
      InputStream in = zip.getInputStream(zip.getEntry(DIR + n));
      Bitmap b = BitmapFactory.decodeStream(in);
      in.close();
      if (b != null && px > 0 && (b.getWidth() != px || b.getHeight() != px)) {
        Bitmap sc = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        new Canvas(sc).drawBitmap(b, null, new RectF(0, 0, px, px), new Paint(Paint.FILTER_BITMAP_FLAG));
        b.recycle();
        b = sc;
      }
      if (cache.size() >= 6) cache.clear();
      cache.put(key, b);
      return b;
    } catch (Throwable t) {
      Xlog.log("aaroad: turn arrow not loaded: " + t);  // once: the failed name is kept as shown, with no picture
      if (have == null) have = new HashSet<String>();
      if (n != null) {
        if (cache.size() >= 6) cache.clear();
        cache.put(n + "@" + px, null);
      }
      return null;
    } finally {
      try {
        if (zip != null) zip.close();
      } catch (Throwable ignored) {
      }
    }
  }

  private NavArrow() {}
}
