package de.robv.android.xposed;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;

public final class XposedBridge {
  private XposedBridge() {
    throw new UnsupportedOperationException();
  }

  public static synchronized void log(String text) {
    throw new UnsupportedOperationException();
  }

  public static synchronized void log(Throwable t) {
    throw new UnsupportedOperationException();
  }

  public static Object invokeOriginalMethod(Member method, Object thisObject, Object[] args)
      throws NullPointerException, IllegalAccessException, IllegalArgumentException,
             InvocationTargetException {
    throw new UnsupportedOperationException();
  }

  public static XC_MethodHook.Unhook hookMethod(Member hookMethod, XC_MethodHook callback) {
    throw new UnsupportedOperationException();
  }
}
