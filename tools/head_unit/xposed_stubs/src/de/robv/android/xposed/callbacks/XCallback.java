package de.robv.android.xposed.callbacks;

public abstract class XCallback {
  public static final int PRIORITY_DEFAULT = 50;
  public final int priority;

  public XCallback() {
    throw new UnsupportedOperationException();
  }

  public XCallback(int priority) {
    throw new UnsupportedOperationException();
  }

  public static abstract class Param {
    protected Param() {
      throw new UnsupportedOperationException();
    }

    public Object getObjectExtra(String key) {
      throw new UnsupportedOperationException();
    }

    public void setObjectExtra(String key, Object o) {
      throw new UnsupportedOperationException();
    }
  }
}
