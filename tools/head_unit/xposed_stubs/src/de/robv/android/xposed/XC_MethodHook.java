package de.robv.android.xposed;

import de.robv.android.xposed.callbacks.XCallback;
import java.lang.reflect.Member;

public abstract class XC_MethodHook extends XCallback {
  public XC_MethodHook() {
    throw new UnsupportedOperationException();
  }

  public XC_MethodHook(int priority) {
    throw new UnsupportedOperationException();
  }

  protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    throw new UnsupportedOperationException();
  }

  protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    throw new UnsupportedOperationException();
  }

  public static final class MethodHookParam extends XCallback.Param {
    public Member method;
    public Object thisObject;
    public Object[] args;

    public Object getResult() {
      throw new UnsupportedOperationException();
    }

    public void setResult(Object result) {
      throw new UnsupportedOperationException();
    }

    public Throwable getThrowable() {
      throw new UnsupportedOperationException();
    }

    public boolean hasThrowable() {
      throw new UnsupportedOperationException();
    }

    public void setThrowable(Throwable throwable) {
      throw new UnsupportedOperationException();
    }

    public Object getResultOrThrowable() throws Throwable {
      throw new UnsupportedOperationException();
    }
  }

  public class Unhook {
    public Member getHookedMethod() {
      throw new UnsupportedOperationException();
    }

    public XC_MethodHook getCallback() {
      throw new UnsupportedOperationException();
    }

    public void unhook() {
      throw new UnsupportedOperationException();
    }
  }
}
