package io.github.releasekite.internal

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import io.github.releasekite.core.InstallOutcome
import io.github.releasekite.core.InstallOutcomeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.7.0：PackageInstaller 状态细分、MY_PACKAGE_REPLACED 与结果持久化。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InstallOutcomeReceiverTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val store = SharedPrefsUpdateStore(application)

    @Before
    fun clearOutcome() {
        store.savePendingInstallOutcome(null)
        store.installerLaunchedVersion = null
        store.installerLaunchedVersionCode = null
        store.downloadedVersion = null
        store.downloadedApkPath = null
    }

    @Test
    fun mapsPackageInstallerStatusToFineGrainedKinds() {
        assertEquals(
            InstallOutcomeKind.SUCCESS,
            InstallResultReceiver.installOutcomeKindForStatus(PackageInstaller.STATUS_SUCCESS),
        )
        assertEquals(
            InstallOutcomeKind.CANCELLED,
            InstallResultReceiver.installOutcomeKindForStatus(PackageInstaller.STATUS_FAILURE_ABORTED),
        )
        assertEquals(
            InstallOutcomeKind.BLOCKED,
            InstallResultReceiver.installOutcomeKindForStatus(PackageInstaller.STATUS_FAILURE_BLOCKED),
        )
        listOf(
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_STORAGE,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            PackageInstaller.STATUS_FAILURE,
        ).forEach { status ->
            assertEquals(
                "status=$status 应归为 FAILED",
                InstallOutcomeKind.FAILED,
                InstallResultReceiver.installOutcomeKindForStatus(status),
            )
        }
        assertEquals(
            InstallOutcomeKind.UNKNOWN,
            InstallResultReceiver.installOutcomeKindForStatus(PackageInstaller.STATUS_PENDING_USER_ACTION),
        )
    }

    @Test
    fun installResultReceiverPersistsOutcomeAcrossStoreInstances() {
        val intent = Intent(InstallResultReceiver.ACTION_INSTALL_STATUS).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_BLOCKED)
            putExtra(InstallResultReceiver.EXTRA_VERSION_NAME, "2.0.0")
            putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, "blocked by policy")
        }
        InstallResultReceiver().onReceive(application, intent)

        val expected = InstallOutcome("2.0.0", InstallOutcomeKind.BLOCKED, "blocked by policy")
        assertEquals(expected, store.pendingInstallOutcome())
        assertEquals(expected, SharedPrefsUpdateStore(application).pendingInstallOutcome())

        store.savePendingInstallOutcome(null)
        assertNull(store.pendingInstallOutcome())
    }

    @Test
    fun pendingUserActionDoesNotPersistTerminalOutcome() {
        val intent = Intent(InstallResultReceiver.ACTION_INSTALL_STATUS).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            putExtra(InstallResultReceiver.EXTRA_VERSION_NAME, "2.0.0")
        }
        InstallResultReceiver().onReceive(application, intent)
        assertNull(store.pendingInstallOutcome())
    }

    @Test
    fun packageReplacedReceiverRecordsSuccessForLaunchedVersion() {
        store.markInstallerLaunched("2.0.0", 1L)
        PackageReplacedReceiver().onReceive(application, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

        val outcome = store.pendingInstallOutcome()
        assertEquals(InstallOutcomeKind.SUCCESS, outcome?.kind)
        assertEquals("2.0.0", outcome?.versionName)
    }
}
