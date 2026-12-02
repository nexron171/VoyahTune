package ru.voyahtune.installer;

import android.app.Application;

import com.flyfishxu.kadb.cert.KadbCert;
import com.flyfishxu.kadb.cert.KadbCertPolicy;
import com.flyfishxu.kadb.cert.OkioFilePrivateKeyStore;

import java.io.File;
import java.io.IOException;
import java.util.Collections;

import okio.FileSystem;
import okio.Path;

public final class InstallerApplication extends Application {
    interface TestConnectionFactory {
        HeadUnitConnection open() throws IOException;
    }

    TestConnectionFactory testConnections;
    ReleaseCatalog.Loader catalogLoader = ReleaseCatalog::loadVersions;
    NativeInstaller.AdbOverride installerAdbOverride;

    @Override
    public void onCreate() {
        super.onCreate();
        File privateKey = new File(getNoBackupFilesDir(), "adb-host.pem");
        var storage = new OkioFilePrivateKeyStore(Path.get(privateKey), FileSystem.SYSTEM);
        KadbCert.INSTANCE.configure(storage, new KadbCertPolicy(), Collections.emptyList());
    }
}
