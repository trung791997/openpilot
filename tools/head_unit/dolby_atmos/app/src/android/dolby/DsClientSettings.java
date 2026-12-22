package android.dolby;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * Exact Parcelable mirror of HTC/Dolby DAX1 android.dolby.DsClientSettings.
 * Verified boolean[] order from Atmos.apk DEX:
 *   [0] isGeqOn
 *   [1] isDialogEnhancerOn
 *   [2] isVolumeLevellerOn
 *   [3] isHeadphoneVirtualizerOn
 *   [4] isSpeakerVirtualizerOn
 */
public class DsClientSettings implements Parcelable {
    private boolean isGeqOn;
    private boolean isDialogEnhancerOn;
    private boolean isVolumeLevellerOn;
    private boolean isHeadphoneVirtualizerOn;
    private boolean isSpeakerVirtualizerOn;

    public static final Parcelable.Creator<DsClientSettings> CREATOR =
            new Parcelable.Creator<DsClientSettings>() {
                @Override
                public DsClientSettings createFromParcel(Parcel in) {
                    return new DsClientSettings(in);
                }

                @Override
                public DsClientSettings[] newArray(int size) {
                    return new DsClientSettings[size];
                }
            };

    public DsClientSettings() {
    }

    public DsClientSettings(Parcel in) {
        readFromParcel(in);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public void readFromParcel(Parcel in) {
        boolean[] flags = new boolean[5];
        in.readBooleanArray(flags);
        isGeqOn = flags[0];
        isDialogEnhancerOn = flags[1];
        isVolumeLevellerOn = flags[2];
        isHeadphoneVirtualizerOn = flags[3];
        isSpeakerVirtualizerOn = flags[4];
    }

    @Override
    public void writeToParcel(Parcel out, int flags) {
        boolean[] arr = new boolean[5];
        arr[0] = isGeqOn;
        arr[1] = isDialogEnhancerOn;
        arr[2] = isVolumeLevellerOn;
        arr[3] = isHeadphoneVirtualizerOn;
        arr[4] = isSpeakerVirtualizerOn;
        out.writeBooleanArray(arr);
    }

    public boolean getGeqOn() { return isGeqOn; }
    public void setGeqOn(boolean on) { isGeqOn = on; }

    public boolean getDialogEnhancerOn() { return isDialogEnhancerOn; }
    public void setDialogEnhancerOn(boolean on) { isDialogEnhancerOn = on; }

    public boolean getVolumeLevellerOn() { return isVolumeLevellerOn; }
    public void setVolumeLevellerOn(boolean on) { isVolumeLevellerOn = on; }

    public boolean getHeadphoneVirtualizerOn() { return isHeadphoneVirtualizerOn; }
    public void setHeadphoneVirtualizerOn(boolean on) { isHeadphoneVirtualizerOn = on; }

    public boolean getSpeakerVirtualizerOn() { return isSpeakerVirtualizerOn; }
    public void setSpeakerVirtualizerOn(boolean on) { isSpeakerVirtualizerOn = on; }
}
