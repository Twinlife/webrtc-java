/*
 *  Copyright (c) 2026 twinlife SA.
 *  SPDX-License-Identifier: AGPL-3.0-only
 *
 *  Contributors:
 *   Romain Kolb (romain.kolb@skyrock.com)
 */

package org.webrtc.smoke;

import android.app.Instrumentation;
import android.content.Context;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.platform.app.InstrumentationRegistry;

import org.webrtc.PeerConnectionFactory;

import java.io.IOException;
import java.io.InputStream;

/**
 * Helpers shared by the smoke tests.
 * <p>
 * The WebRTC, SQLCipher, libwebsockets and crypto JNI entry points are all in
 * libjingle_peerconnection_so.so, which is loaded by PeerConnectionFactory.initialize():
 * every test must call initializeWebRtc() first, as the application does.
 */
final class SmokeTestSupport {
    private static final String LOG_TAG = "SmokeTestSupport";
    private static final boolean DEBUG = false;

    private static boolean sInitialized = false;

    private SmokeTestSupport() {
    }

    @NonNull
    static Context getContext() {

        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    /**
     * Load the native library and initialize the WebRTC globals once for the test process.
     */
    static synchronized void initializeWebRtc() {
        if (DEBUG) {
            Log.d(LOG_TAG, "initializeWebRtc: initialized=" + sInitialized);
        }

        if (sInitialized) {

            return;
        }

        // Same options as AndroidTwinlifeImpl.onCreate().
        final PeerConnectionFactory.InitializationOptions.Builder builder = PeerConnectionFactory.InitializationOptions.builder(getContext());
        builder.setEnableInternalTracer(false);
        PeerConnectionFactory.initialize(builder.createInitializationOptions());
        sInitialized = true;
    }

    /**
     * Grant a runtime permission declared in the manifest to the test package.  Gradle already grants
     * them when it installs the test package, this is for a package installed with "adb install".
     * Some devices refuse (MIUI unless "USB debugging (Security settings)" is enabled): the caller
     * must check the permission.
     *
     * @param permission the permission to grant.
     */
    static void grantPermission(@NonNull String permission) {
        if (DEBUG) {
            Log.d(LOG_TAG, "grantPermission: permission=" + permission);
        }

        final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        final String packageName = instrumentation.getTargetContext().getPackageName();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                instrumentation.getUiAutomation().grantRuntimePermission(packageName, permission);
            } catch (SecurityException exception) {
                if (DEBUG) {
                    Log.e(LOG_TAG, "grantPermission refused", exception);
                }
            }

            return;
        }

        // The command runs asynchronously: it is finished when its output reaches the end of file.
        final ParcelFileDescriptor output = instrumentation.getUiAutomation().executeShellCommand("pm grant " + packageName + " " + permission);
        try (InputStream inputStream = new ParcelFileDescriptor.AutoCloseInputStream(output)) {
            final byte[] buffer = new byte[256];
            //noinspection StatementWithEmptyBody
            while (inputStream.read(buffer) >= 0) {
            }
        } catch (IOException exception) {
            if (DEBUG) {
                Log.e(LOG_TAG, "grantPermission failed", exception);
            }
        }
    }
}
