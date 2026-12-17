package de.robv.android.xposed;

public abstract class XC_MethodReplacement extends XC_MethodHook {
  public XC_MethodReplacement() {
    throw new UnsupportedOperationException();
  }

  public XC_MethodReplacement(int priority) {
    throw new UnsupportedOperationException();
  }

  @Override
  protected final void beforeHookedMethod(MethodHookParam param) throws Throwable {
    throw new UnsupportedOperationException();
  }

  @Override
  protected final void afterHookedMethod(MethodHookParam param) throws Throwable {
    throw new UnsupportedOperationException();
  }

  protected abstract Object replaceHookedMethod(MethodHookParam param) throws Throwable;
}
