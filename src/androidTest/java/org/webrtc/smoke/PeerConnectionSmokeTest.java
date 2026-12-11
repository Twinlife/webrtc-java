/*
 *  Copyright (c) 2026 twinlife SA.
 *  SPDX-License-Identifier: AGPL-3.0-only
 *
 *  Contributors:
 *   Romain Kolb (romain.kolb@skyrock.com)
 */

package org.webrtc.smoke;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.CryptoOptions;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpCapabilities;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Smoke tests of the WebRTC part of libjingle_peerconnection_so.so: two peer connections of the
 * same process are connected to each other, with the configuration used by PeerConnectionServiceImpl.
 * <p>
 * They are meant to be run on a device after the library is rebuilt and before it is delivered.
 * A missing JNI entry point, a Java method that the native code cannot find or a broken class
 * lookup makes them fail or crash.
 */
@RunWith(AndroidJUnit4.class)
public class PeerConnectionSmokeTest {
    private static final String LOG_TAG = "PeerConnectionSmokeTest";
    private static final boolean DEBUG = false;

    private static final int PAYLOAD_SIZE = 16 * 1024;
    private static final long MEDIA_TIMEOUT_MS = 15000;
    private static final long MEDIA_POLL_MS = 250;

    @BeforeClass
    public static void setUpClass() {

        SmokeTestSupport.initializeWebRtc();
    }

    /**
     * Data only session, as used for the conversations: the factory has no audio device module
     * and no video codec factory.
     */
    @Test
    public void dataChannelLoopback() throws InterruptedException {
        if (DEBUG) {
            Log.d(LOG_TAG, "dataChannelLoopback");
        }

        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final PeerConnectionFactory.Builder builder = PeerConnectionFactory.builder();
        builder.setOptions(createOptions());
        builder.setHostnames(createHostnames());
        final PeerConnectionFactory peerConnectionFactory = builder.createPeerConnectionFactory();
        LoopbackPeer caller = null;
        LoopbackPeer callee = null;
        try {
            final PeerConnection.RTCConfiguration configuration = createConfiguration(false);
            caller = new LoopbackPeer("caller", executor, peerConnectionFactory, configuration);
            callee = new LoopbackPeer("callee", executor, peerConnectionFactory, configuration);
            LoopbackPeer.connect(caller, callee);

            caller.createDataChannel("smoke");
            caller.startOffer();
            caller.awaitConnected();
            callee.awaitConnected();
            caller.awaitDataChannelOpen();
            callee.awaitDataChannelOpen();

            final String offer = caller.getLocalSdp();
            assertNotNull(offer);
            assertTrue("no data channel in the offer", offer.contains("m=application"));

            final byte[] payload = new byte[PAYLOAD_SIZE];
            new Random(1).nextBytes(payload);
            caller.send(payload, true);
            final LoopbackPeer.Message received = callee.awaitMessage();
            assertTrue(received.isBinary());
            assertArrayEquals(payload, received.getData());

            final byte[] reply = "smoke test reply".getBytes(StandardCharsets.UTF_8);
            callee.sendBuffer(reply, false);
            final LoopbackPeer.Message answer = caller.awaitMessage();
            assertFalse(answer.isBinary());
            assertArrayEquals(reply, answer.getData());

        } finally {
            dispose(caller);
            dispose(callee);
            peerConnectionFactory.dispose();
            executor.shutdown();
        }
    }

    /**
     * Audio session, as used for the calls: the factory has the Java audio device module and the
     * hardware video codec factories.  The caller sends the microphone and the test checks that
     * the callee receives RTP packets.  The speaker is muted.
     * <p>
     * The test is skipped when the RECORD_AUDIO permission is not granted: check that it was run.
     */
    @Test
    public void audioLoopback() throws InterruptedException {
        if (DEBUG) {
            Log.d(LOG_TAG, "audioLoopback");
        }

        final Context context = SmokeTestSupport.getContext();
        SmokeTestSupport.grantPermission(Manifest.permission.RECORD_AUDIO);
        // Skipped, not failed, when the device does not let the test get the microphone.
        assumeTrue("the RECORD_AUDIO permission is not granted to " + context.getPackageName(),
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED);

        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final JavaAudioDeviceModule audioDeviceModule = JavaAudioDeviceModule.builder(context)
                .setEnableVolumeLogger(false).createAudioDeviceModule();
        audioDeviceModule.setSpeakerMute(true);

        final PeerConnectionFactory.Builder builder = PeerConnectionFactory.builder();
        builder.setOptions(createOptions());
        builder.setHostnames(createHostnames());
        builder.setVideoEncoderFactory(new DefaultVideoEncoderFactory(null, false, true));
        builder.setVideoDecoderFactory(new DefaultVideoDecoderFactory(null));
        builder.setAudioDeviceModule(audioDeviceModule);
        final PeerConnectionFactory peerConnectionFactory = builder.createPeerConnectionFactory();
        AudioSource audioSource = null;
        AudioTrack audioTrack = null;
        LoopbackPeer caller = null;
        LoopbackPeer callee = null;
        try {
            final RtpCapabilities audioCapabilities = peerConnectionFactory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO);
            assertTrue("opus is not in the audio sender capabilities", hasCodec(audioCapabilities, "opus"));

            // The video codecs depend on the device: only check that they can be listed.
            assertNotNull(peerConnectionFactory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO));
            assertNotNull(peerConnectionFactory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO));

            audioSource = peerConnectionFactory.createAudioSource(new MediaConstraints());
            assertNotNull(audioSource);
            audioTrack = peerConnectionFactory.createAudioTrack("audio0", audioSource);
            assertNotNull(audioTrack);

            final PeerConnection.RTCConfiguration configuration = createConfiguration(true);
            caller = new LoopbackPeer("caller", executor, peerConnectionFactory, configuration);
            callee = new LoopbackPeer("callee", executor, peerConnectionFactory, configuration);
            LoopbackPeer.connect(caller, callee);

            caller.addTrack(audioTrack);
            caller.startOffer();
            caller.awaitConnected();
            callee.awaitConnected();
            callee.awaitRemoteTrack();

            final String offer = caller.getLocalSdp();
            assertNotNull(offer);
            assertTrue("no audio in the offer", offer.contains("m=audio"));
            assertTrue("no opus codec in the offer", offer.contains("opus/48000"));

            long packets = 0;
            final long deadline = SystemClock.elapsedRealtime() + MEDIA_TIMEOUT_MS;
            while (packets == 0 && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(MEDIA_POLL_MS);
                packets = callee.getInboundAudioPackets();
            }
            assertTrue("the callee received no audio packet", packets > 0);

        } finally {
            dispose(caller);
            dispose(callee);
            if (audioTrack != null) {
                audioTrack.dispose();
            }
            if (audioSource != null) {
                audioSource.dispose();
            }
            peerConnectionFactory.dispose();
            audioDeviceModule.release();
            executor.shutdown();
        }
    }

    //
    // Private methods
    //

    /**
     * Use every network interface, including the loopback one, so that the tests do not depend
     * on the device being connected to a network.
     */
    @NonNull
    private static PeerConnectionFactory.Options createOptions() {

        final PeerConnectionFactory.Options options = new PeerConnectionFactory.Options();
        options.networkIgnoreMask = 0;
        return options;
    }

    /**
     * Static hostname resolution is specific to our library, give it one entry to convert.
     */
    @NonNull
    private static List<PeerConnection.ServerAddr> createHostnames() {

        return Collections.singletonList(new PeerConnection.ServerAddr("smoke-test.invalid", "127.0.0.1", null));
    }

    /**
     * Same configuration as PeerConnectionServiceImpl.createConfiguration(), without ICE server.
     */
    @NonNull
    private static PeerConnection.RTCConfiguration createConfiguration(boolean withMedia) {

        final PeerConnection.RTCConfiguration configuration = new PeerConnection.RTCConfiguration(new ArrayList<>());
        configuration.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        configuration.enableImplicitRollback = true;
        configuration.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
        configuration.turnPortPrunePolicy = PeerConnection.PortPrunePolicy.PRUNE_BASED_ON_PRIORITY;
        configuration.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        configuration.tcpCandidatePolicy = withMedia ? PeerConnection.TcpCandidatePolicy.DISABLED : PeerConnection.TcpCandidatePolicy.ENABLED;
        configuration.hostAddresses = createHostnames();

        final CryptoOptions.Builder cryptoBuilder = CryptoOptions.builder();
        cryptoBuilder.setEnableAes128Sha1_32CryptoCipher(false);
        cryptoBuilder.setEnableGcmCryptoSuites(true);
        cryptoBuilder.setRequireFrameEncryption(false);
        cryptoBuilder.setEnableEncryptedRtpHeaderExtensions(false);
        configuration.cryptoOptions = cryptoBuilder.createCryptoOptions();
        return configuration;
    }

    private static boolean hasCodec(@NonNull RtpCapabilities capabilities, @NonNull String name) {

        for (RtpCapabilities.CodecCapability codec : capabilities.codecs) {
            if (name.equalsIgnoreCase(codec.name)) {
                return true;
            }
        }
        return false;
    }

    private static void dispose(@Nullable LoopbackPeer peer) throws InterruptedException {

        if (peer != null) {
            peer.dispose();
        }
    }
}
