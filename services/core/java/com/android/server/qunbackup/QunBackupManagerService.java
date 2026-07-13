package com.android.server.qunbackup;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.AppGlobals;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Environment;
import android.os.IQunBackupManager;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.QunBackupInfo;
import android.os.RemoteException;
import android.os.UserHandle;
import android.util.AtomicFile;
import android.util.Slog;
import android.util.Xml;

import com.android.internal.annotations.GuardedBy;
import com.android.internal.util.XmlUtils;
import com.android.server.SystemService;
import com.android.server.pm.Installer;
import com.android.server.pm.Installer.InstallerException;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;

public final class QunBackupManagerService extends SystemService {
    private static final String TAG = "QunBackupManager";
    private static final String SERVICE_NAME = "qunbackup";

    private static final String QUN_BACKUP_PACKAGE = "com.qundev.qunbackup";
    // com.gg.system (ggsystem) đã gộp chức năng của QunBackup; cho phép nó gọi service này.
    private static final String GG_SYSTEM_PACKAGE = "com.gg.system";
    private static final String TARGET_PACKAGE = "com.ss.android.ugc.trill";

    private static final String DATA_DIR = "qunbackup";
    private static final String METADATA_FILE = "backups.xml";

    private static final String TAG_BACKUPS = "backups";
    private static final String TAG_BACKUP = "backup";
    private static final String ATTR_SNAPSHOT_ID = "snapshotId";
    private static final String ATTR_USER_ID = "userId";
    private static final String ATTR_CREATED = "created";
    private static final String ATTR_PACKAGE = "package";

    private static final int STORAGE_FLAGS = Installer.FLAG_STORAGE_CE | Installer.FLAG_STORAGE_DE;

    private final Object mLock = new Object();
    private final Context mContext;
    private final Installer mInstaller;
    private final AtomicFile mMetadataFile;

    @GuardedBy("mLock")
    private final ArrayList<QunBackupInfo> mBackups = new ArrayList<>();

    private final IQunBackupManager.Stub mBinder = new IQunBackupManager.Stub() {
        @Override
        public QunBackupInfo createTrillBackup() {
            return QunBackupManagerService.this.createTrillBackup();
        }

        @Override
        public QunBackupInfo[] getTrillBackups() {
            return QunBackupManagerService.this.getTrillBackups();
        }

        @Override
        public void restoreTrillBackup(int snapshotId) {
            QunBackupManagerService.this.restoreTrillBackup(snapshotId);
        }

        @Override
        public void deleteTrillBackup(int snapshotId) {
            QunBackupManagerService.this.deleteTrillBackup(snapshotId);
        }

        @Override
        public void exportTrillBackup(int snapshotId, ParcelFileDescriptor outputFd) {
            QunBackupManagerService.this.exportTrillBackup(snapshotId, outputFd);
        }

        @Override
        public QunBackupInfo restoreTrillBackupFromZip(ParcelFileDescriptor inputFd) {
            return QunBackupManagerService.this.restoreTrillBackupFromZip(inputFd);
        }
    };

    public QunBackupManagerService(@NonNull Context context, @NonNull Installer installer) {
        super(context);
        mContext = context;
        mInstaller = installer;
        final File dir = new File(Environment.getDataSystemDirectory(), DATA_DIR);
        mMetadataFile = new AtomicFile(new File(dir, METADATA_FILE), "qunbackup-metadata");
    }

    @Override
    public void onStart() {
        synchronized (mLock) {
            loadBackupsLocked();
        }
        publishBinderService(SERVICE_NAME, mBinder);
    }

    private QunBackupInfo createTrillBackup() {
        enforceCaller();
        final int userId = UserHandle.getCallingUserId();
        getTargetApplicationInfo(userId);
        forceStopTargetPackage(userId, "backup");
        final int snapshotId;
        final QunBackupInfo backup;
        synchronized (mLock) {
            snapshotId = generateSnapshotIdLocked();
            backup = new QunBackupInfo(snapshotId, userId, System.currentTimeMillis(), TARGET_PACKAGE);
        }

        try {
            if (!mInstaller.createQunBackupAppData(TARGET_PACKAGE, userId, snapshotId,
                    STORAGE_FLAGS)) {
                throw new IllegalStateException("installd was not ready");
            }
        } catch (InstallerException e) {
            Slog.e(TAG, "Failed to backup " + TARGET_PACKAGE + " for user " + userId
                    + " backup " + snapshotId, e);
            throw new IllegalStateException("Failed to backup " + TARGET_PACKAGE + ": "
                    + e.getMessage(), e);
        }

        synchronized (mLock) {
            mBackups.add(backup);
            sortBackupsLocked();
            saveBackupsLocked();
        }
        return backup;
    }

    private QunBackupInfo[] getTrillBackups() {
        enforceCaller();
        final int userId = UserHandle.getCallingUserId();
        synchronized (mLock) {
            pruneMissingBackupsLocked(userId);
            final ArrayList<QunBackupInfo> result = new ArrayList<>();
            for (int i = 0; i < mBackups.size(); i++) {
                final QunBackupInfo info = mBackups.get(i);
                if (info.userId == userId && TARGET_PACKAGE.equals(info.packageName)) {
                    result.add(info);
                }
            }
            return result.toArray(new QunBackupInfo[0]);
        }
    }

    private void restoreTrillBackup(int snapshotId) {
        enforceCaller();
        final int userId = UserHandle.getCallingUserId();
        final ApplicationInfo appInfo = getTargetApplicationInfo(userId);
        forceStopTargetPackage(userId, "restore");
        final QunBackupInfo backup;
        synchronized (mLock) {
            backup = findBackupOrThrowLocked(userId, snapshotId);
        }

        try {
            if (!mInstaller.hasQunBackupAppData(backup.packageName, userId, backup.snapshotId,
                    STORAGE_FLAGS)) {
                throw new IllegalStateException("Backup data is missing");
            }
            if (!mInstaller.restoreQunBackupAppData(backup.packageName,
                    UserHandle.getAppId(appInfo.uid), appInfo.seInfo, userId, backup.snapshotId,
                    STORAGE_FLAGS)) {
                throw new IllegalStateException("installd was not ready");
            }
        } catch (InstallerException e) {
            Slog.e(TAG, "Failed to restore " + backup.packageName + " for user " + userId
                    + " snapshot " + snapshotId, e);
            throw new IllegalStateException("Failed to restore " + backup.packageName + ": "
                    + e.getMessage(), e);
        }
    }

    private void deleteTrillBackup(int snapshotId) {
        enforceCaller();
        final int userId = UserHandle.getCallingUserId();
        final QunBackupInfo backup;
        synchronized (mLock) {
            backup = findBackupOrThrowLocked(userId, snapshotId);
        }

        try {
            if (!mInstaller.destroyQunBackupAppData(backup.packageName, userId, backup.snapshotId,
                    STORAGE_FLAGS)) {
                throw new IllegalStateException("installd was not ready");
            }
        } catch (InstallerException e) {
            Slog.e(TAG, "Failed to delete backup " + backup.snapshotId + " for user " + userId, e);
            throw new IllegalStateException("Failed to delete backup " + backup.snapshotId + ": "
                    + e.getMessage(), e);
        }

        synchronized (mLock) {
            mBackups.remove(backup);
            saveBackupsLocked();
        }
    }

    private void exportTrillBackup(int snapshotId, @NonNull ParcelFileDescriptor outputFd) {
        enforceCaller();
        final int userId = UserHandle.getCallingUserId();
        final QunBackupInfo backup;
        synchronized (mLock) {
            backup = findBackupOrThrowLocked(userId, snapshotId);
        }

        try {
            if (!mInstaller.hasQunBackupAppData(backup.packageName, userId, backup.snapshotId,
                    STORAGE_FLAGS)) {
                throw new IllegalStateException("Backup data is missing");
            }
            if (!mInstaller.exportQunBackupAppData(backup.packageName, userId, backup.snapshotId,
                    STORAGE_FLAGS, outputFd)) {
                throw new IllegalStateException("installd was not ready");
            }
        } catch (InstallerException e) {
            Slog.e(TAG, "Failed to export backup " + backup.snapshotId + " for user " + userId, e);
            throw new IllegalStateException("Failed to export backup " + backup.snapshotId + ": "
                    + e.getMessage(), e);
        } finally {
            libcore.io.IoUtils.closeQuietly(outputFd);
        }
    }

    private QunBackupInfo restoreTrillBackupFromZip(@NonNull ParcelFileDescriptor inputFd) {
        enforceCaller();
        final int userId = UserHandle.getCallingUserId();
        final ApplicationInfo appInfo = getTargetApplicationInfo(userId);
        forceStopTargetPackage(userId, "server restore");
        final int snapshotId;
        final QunBackupInfo backup;
        synchronized (mLock) {
            snapshotId = generateSnapshotIdLocked();
            backup = new QunBackupInfo(snapshotId, userId, System.currentTimeMillis(), TARGET_PACKAGE);
        }

        boolean imported = false;
        try {
            if (!mInstaller.importQunBackupAppData(TARGET_PACKAGE, UserHandle.getAppId(appInfo.uid),
                    userId, snapshotId, STORAGE_FLAGS, inputFd)) {
                throw new IllegalStateException("installd was not ready");
            }
            imported = true;
        } catch (InstallerException e) {
            Slog.e(TAG, "Failed to import backup zip for " + TARGET_PACKAGE + " user " + userId
                    + " backup " + snapshotId, e);
            throw new IllegalStateException("Failed to import backup zip for " + TARGET_PACKAGE
                    + ": " + e.getMessage(), e);
        } finally {
            libcore.io.IoUtils.closeQuietly(inputFd);
            if (!imported) {
                try {
                    mInstaller.destroyQunBackupAppData(TARGET_PACKAGE, userId, snapshotId,
                            STORAGE_FLAGS);
                } catch (InstallerException e) {
                    Slog.w(TAG, "Failed to clear partial imported backup " + snapshotId, e);
                }
            }
        }

        synchronized (mLock) {
            mBackups.add(backup);
            sortBackupsLocked();
            saveBackupsLocked();
        }

        restoreTrillBackup(snapshotId);
        return backup;
    }

    private void enforceCaller() {
        final int callingUid = Binder.getCallingUid();
        if (callingUid == Process.SYSTEM_UID || callingUid == Process.ROOT_UID) {
            return;
        }

        final int userId = UserHandle.getUserId(callingUid);
        final String[] packages = mContext.getPackageManager().getPackagesForUid(callingUid);
        if (packages != null) {
            for (int i = 0; i < packages.length; i++) {
                final String pkg = packages[i];
                if ((QUN_BACKUP_PACKAGE.equals(pkg) || GG_SYSTEM_PACKAGE.equals(pkg))
                        && isPrivilegedPackage(pkg, userId)) {
                    return;
                }
            }
        }
        throw new SecurityException("Caller is not allowed to use " + SERVICE_NAME);
    }

    private boolean isPrivilegedPackage(@NonNull String packageName, int userId) {
        final long token = Binder.clearCallingIdentity();
        try {
            final ApplicationInfo info = AppGlobals.getPackageManager().getApplicationInfo(packageName,
                    0, userId);
            return info != null && info.isPrivilegedApp();
        } catch (Exception e) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private ApplicationInfo getTargetApplicationInfo(int userId) {
        final long token = Binder.clearCallingIdentity();
        try {
            final ApplicationInfo info = AppGlobals.getPackageManager().getApplicationInfo(TARGET_PACKAGE,
                    PackageManager.MATCH_DIRECT_BOOT_AWARE
                            | PackageManager.MATCH_DIRECT_BOOT_UNAWARE,
                    userId);
            if (info == null) {
                throw new IllegalStateException(TARGET_PACKAGE + " is not installed for user " + userId);
            }
            return info;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Unable to query " + TARGET_PACKAGE, e);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void forceStopTargetPackage(int userId, @NonNull String operation) {
        final long token = Binder.clearCallingIdentity();
        try {
            ActivityManager.getService().forceStopPackage(TARGET_PACKAGE, userId);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to stop " + TARGET_PACKAGE + " before "
                    + operation + ": " + e.getMessage(), e);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    @GuardedBy("mLock")
    private int generateSnapshotIdLocked() {
        int snapshotId = (int) (System.currentTimeMillis() & 0x7fffffff);
        if (snapshotId == 0) {
            snapshotId = 1;
        }
        while (findBackupLocked(UserHandle.getCallingUserId(), snapshotId) != null) {
            snapshotId++;
            if (snapshotId <= 0) {
                snapshotId = 1;
            }
        }
        return snapshotId;
    }

    @GuardedBy("mLock")
    private QunBackupInfo findBackupOrThrowLocked(int userId, int snapshotId) {
        final QunBackupInfo info = findBackupLocked(userId, snapshotId);
        if (info == null) {
            throw new IllegalArgumentException("Unknown backup " + snapshotId);
        }
        return info;
    }

    @GuardedBy("mLock")
    @Nullable
    private QunBackupInfo findBackupLocked(int userId, int snapshotId) {
        for (int i = 0; i < mBackups.size(); i++) {
            final QunBackupInfo info = mBackups.get(i);
            if (info.userId == userId && info.snapshotId == snapshotId
                    && TARGET_PACKAGE.equals(info.packageName)) {
                return info;
            }
        }
        return null;
    }

    @GuardedBy("mLock")
    private void sortBackupsLocked() {
        mBackups.sort(Comparator.comparingLong((QunBackupInfo info) -> info.createdTimeMillis)
                .reversed());
    }

    @GuardedBy("mLock")
    private void pruneMissingBackupsLocked(int userId) {
        boolean changed = false;
        for (int i = mBackups.size() - 1; i >= 0; i--) {
            final QunBackupInfo info = mBackups.get(i);
            if (info.userId != userId || !TARGET_PACKAGE.equals(info.packageName)) {
                continue;
            }
            try {
                if (!mInstaller.hasQunBackupAppData(info.packageName, userId, info.snapshotId,
                        STORAGE_FLAGS)) {
                    Slog.w(TAG, "Dropping missing backup metadata " + info.snapshotId
                            + " for user " + userId);
                    mBackups.remove(i);
                    changed = true;
                }
            } catch (InstallerException e) {
                Slog.w(TAG, "Unable to validate backup " + info.snapshotId, e);
            }
        }
        if (changed) {
            saveBackupsLocked();
        }
    }

    @GuardedBy("mLock")
    private void loadBackupsLocked() {
        mBackups.clear();
        FileInputStream in = null;
        try {
            in = mMetadataFile.openRead();
            final XmlPullParser parser = Xml.newPullParser();
            parser.setInput(in, null);
            XmlUtils.beginDocument(parser, TAG_BACKUPS);
            final int outerDepth = parser.getDepth();
            int type;
            while ((type = parser.next()) != XmlPullParser.END_DOCUMENT
                    && (type != XmlPullParser.END_TAG || parser.getDepth() > outerDepth)) {
                if (type != XmlPullParser.START_TAG) {
                    continue;
                }
                if (!TAG_BACKUP.equals(parser.getName())) {
                    XmlUtils.skipCurrentTag(parser);
                    continue;
                }
                final int snapshotId = XmlUtils.readIntAttribute(parser, ATTR_SNAPSHOT_ID);
                final int userId = XmlUtils.readIntAttribute(parser, ATTR_USER_ID);
                final long created = XmlUtils.readLongAttribute(parser, ATTR_CREATED);
                final String packageName = XmlUtils.readStringAttribute(parser, ATTR_PACKAGE);
                if (TARGET_PACKAGE.equals(packageName)) {
                    mBackups.add(new QunBackupInfo(snapshotId, userId, created, packageName));
                }
            }
            sortBackupsLocked();
        } catch (IOException e) {
            if (mMetadataFile.exists()) {
                Slog.w(TAG, "Failed to read backup metadata", e);
            }
        } catch (XmlPullParserException e) {
            Slog.w(TAG, "Failed to parse backup metadata", e);
        } finally {
            libcore.io.IoUtils.closeQuietly(in);
        }
    }

    @GuardedBy("mLock")
    private void saveBackupsLocked() {
        FileOutputStream out = null;
        try {
            out = mMetadataFile.startWrite();
            final XmlSerializer serializer = Xml.newSerializer();
            serializer.setOutput(out, "utf-8");
            serializer.startDocument(null, true);
            serializer.startTag(null, TAG_BACKUPS);
            for (int i = 0; i < mBackups.size(); i++) {
                final QunBackupInfo info = mBackups.get(i);
                serializer.startTag(null, TAG_BACKUP);
                XmlUtils.writeIntAttribute(serializer, ATTR_SNAPSHOT_ID, info.snapshotId);
                XmlUtils.writeIntAttribute(serializer, ATTR_USER_ID, info.userId);
                XmlUtils.writeLongAttribute(serializer, ATTR_CREATED, info.createdTimeMillis);
                XmlUtils.writeStringAttribute(serializer, ATTR_PACKAGE, info.packageName);
                serializer.endTag(null, TAG_BACKUP);
            }
            serializer.endTag(null, TAG_BACKUPS);
            serializer.endDocument();
            mMetadataFile.finishWrite(out);
        } catch (IOException e) {
            if (out != null) {
                mMetadataFile.failWrite(out);
            }
            Slog.w(TAG, "Failed to write backup metadata", e);
        }
    }
}
