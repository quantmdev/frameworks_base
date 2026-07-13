package android.os;

import android.annotation.NonNull;

/** @hide */
public final class QunBackupInfo implements Parcelable {
    public final int snapshotId;
    public final int userId;
    public final long createdTimeMillis;
    public final String packageName;

    public QunBackupInfo(int snapshotId, int userId, long createdTimeMillis,
            @NonNull String packageName) {
        this.snapshotId = snapshotId;
        this.userId = userId;
        this.createdTimeMillis = createdTimeMillis;
        this.packageName = packageName;
    }

    private QunBackupInfo(Parcel in) {
        snapshotId = in.readInt();
        userId = in.readInt();
        createdTimeMillis = in.readLong();
        packageName = in.readString();
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        dest.writeInt(snapshotId);
        dest.writeInt(userId);
        dest.writeLong(createdTimeMillis);
        dest.writeString(packageName);
    }

    @Override
    public int describeContents() {
        return 0;
    }

    public static final Creator<QunBackupInfo> CREATOR = new Creator<QunBackupInfo>() {
        @Override
        public QunBackupInfo createFromParcel(Parcel in) {
            return new QunBackupInfo(in);
        }

        @Override
        public QunBackupInfo[] newArray(int size) {
            return new QunBackupInfo[size];
        }
    };
}
