package de.robv.android.xposed;

public final class XposedHelpers {
  private XposedHelpers() {
    throw new UnsupportedOperationException();
  }

  public static Class<?> findClass(String className, ClassLoader classLoader) {
    throw new UnsupportedOperationException();
  }

  public static XC_MethodHook.Unhook findAndHookMethod(
      Class<?> clazz, String methodName, Object... parameterTypesAndCallback) {
    throw new UnsupportedOperationException();
  }

  public static XC_MethodHook.Unhook findAndHookMethod(
      String className, ClassLoader classLoader, String methodName,
      Object... parameterTypesAndCallback) {
    throw new UnsupportedOperationException();
  }

  public static Object getObjectField(Object obj, String fieldName) {
    throw new UnsupportedOperationException();
  }

  public static void setObjectField(Object obj, String fieldName, Object value) {
    throw new UnsupportedOperationException();
  }

  public static boolean getBooleanField(Object obj, String fieldName) {
    throw new UnsupportedOperationException();
  }

  public static void setBooleanField(Object obj, String fieldName, boolean value) {
    throw new UnsupportedOperationException();
  }

  public static Object callMethod(Object obj, String methodName, Object... args) {
    throw new UnsupportedOperationException();
  }

  public static Object callMethod(
      Object obj, String methodName, Class<?>[] parameterTypes, Object... args) {
    throw new UnsupportedOperationException();
  }

  public static Object newInstance(Class<?> clazz, Object... args) {
    throw new UnsupportedOperationException();
  }

  public static Object newInstance(
      Class<?> clazz, Class<?>[] parameterTypes, Object... args) {
    throw new UnsupportedOperationException();
  }

  public static Object getAdditionalInstanceField(Object obj, String key) {
    throw new UnsupportedOperationException();
  }

  public static Object setAdditionalInstanceField(Object obj, String key, Object value) {
    throw new UnsupportedOperationException();
  }

  public static Object removeAdditionalInstanceField(Object obj, String key) {
    throw new UnsupportedOperationException();
  }
}
