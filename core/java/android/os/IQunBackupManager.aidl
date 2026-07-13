package android.os;

import android.os.QunBackupInfo;

/** @hide */
interface IQunBackupManager {
    QunBackupInfo createTrillBackup();
    QunBackupInfo[] getTrillBackups();
    void restoreTrillBackup(int snapshotId);
    void deleteTrillBackup(int snapshotId);
    void exportTrillBackup(int snapshotId, in ParcelFileDescriptor outputFd);
    QunBackupInfo restoreTrillBackupFromZip(in ParcelFileDescriptor inputFd);
}
