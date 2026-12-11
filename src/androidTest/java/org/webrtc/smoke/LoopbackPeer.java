/*
 *  Copyright (c) 2026 twinlife SA.
 *  SPDX-License-Identifier: AGPL-3.0-only
 *
 *  Contributors:
 *   Romain Kolb (romain.kolb@skyrock.com)
 */

package org.webrtc.smoke;

import static org.junit.Assert.fail;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RTCStats;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One end of an in-process WebRTC session: the signaling (SDP and ICE candidates) is handed
 * directly to the other end, there is no server.
 * <p>
 * The WebRTC observers are called from the WebRTC threads: they only post to the executor,
 * which must be single threaded and shared by the two ends.  The signaling state of both
 * ends is confined to that thread.
 */
final class LoopbackPeer implements PeerConnection.Observer, DataChannel.Observer {
    private static final String LOG_TAG = "LoopbackPeer";
    private static final boolean DEBUG = false;

    static final long TIMEOUT_SECONDS = 20;

    static final class Message {
        @NonNull
        private final byte[] mData;
        private final boolean mBinary;

        Message(@NonNull byte[] data, boolean binary) {
            mData = data;
            mBinary = binary;
        }

        @NonNull
        byte[] getData() {

            return mData;
        }

        boolean isBinary() {

            return mBinary;
        }
    }

    /**
     * SDP operation observer that reports failures and lets each step override what it needs.
     */
    private abstract class SdpStep implements SdpObserver {
        @NonNull
        private final String mStep;

        SdpStep(@NonNull String step) {
            mStep = step;
        }

        @Override
        public void onCreateSuccess(SessionDescription sessionDescription) {
        }

        @Override
        public void onSetSuccess() {
        }

        @Override
        public void onCreateFailure(String error) {

            failure(mStep + " failed: " + error);
        }

        @Override
        public void onSetFailure(String error) {

            failure(mStep + " failed: " + error);
        }
    }

    @NonNull
    private final String mName;
    @NonNull
    private final Executor mExecutor;
    @NonNull
    private final PeerConnection mPeerConnection;
    @NonNull
    private final List<IceCandidate> mPendingCandidates = new ArrayList<>();
    @NonNull
    private final CountDownLatch mConnected = new CountDownLatch(1);
    @NonNull
    private final CountDownLatch mDataChannelOpen = new CountDownLatch(1);
    @NonNull
    private final CountDownLatch mRemoteTrack = new CountDownLatch(1);
    @NonNull
    private final BlockingQueue<Message> mMessages = new LinkedBlockingQueue<>();
    @NonNull
    private final AtomicReference<String> mError = new AtomicReference<>();
    @NonNull
    private final AtomicReference<String> mLocalSdp = new AtomicReference<>();
    @Nullable
    private volatile LoopbackPeer mRemote;

    // Only accessed from the executor thread.
    @Nullable
    private DataChannel mDataChannel;
    private boolean mRemoteDescriptionSet = false;
    private boolean mDisposed = false;

    LoopbackPeer(@NonNull String name, @NonNull Executor executor, @NonNull PeerConnectionFactory peerConnectionFactory,
                 @NonNull PeerConnection.RTCConfiguration configuration) {
        if (DEBUG) {
            Log.d(LOG_TAG, "LoopbackPeer: name=" + name);
        }

        mName = name;
        mExecutor = executor;

        final PeerConnection peerConnection = peerConnectionFactory.createPeerConnection(configuration, this);
        if (peerConnection == null) {
            throw new IllegalStateException(name + ": createPeerConnection failed");
        }
        mPeerConnection = peerConnection;
    }

    /**
     * Link two ends so that each one delivers its SDP and ICE candidates to the other.
     */
    static void connect(@NonNull LoopbackPeer first, @NonNull LoopbackPeer second) {

        first.mRemote = second;
        second.mRemote = first;
    }

    /**
     * Create the outgoing data channel, must be called before startOffer().
     */
    void createDataChannel(@NonNull String label) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " createDataChannel: label=" + label);
        }

        post(() -> {
            final DataChannel dataChannel = mPeerConnection.createDataChannel(label, new DataChannel.Init());
            if (dataChannel == null) {
                failure("createDataChannel failed");
                return;
            }
            mDataChannel = dataChannel;
            dataChannel.registerObserver(this);
        });
    }

    /**
     * Add a local track, must be called before startOffer().
     */
    void addTrack(@NonNull MediaStreamTrack track) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " addTrack: track=" + track.id());
        }

        post(() -> {
            if (mPeerConnection.addTrack(track) == null) {
                failure("addTrack failed");
            }
        });
    }

    /**
     * Start the offer/answer exchange with the other end.
     */
    void startOffer() {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " startOffer");
        }

        post(() -> mPeerConnection.createOffer(new SdpStep("createOffer") {
            @Override
            public void onCreateSuccess(SessionDescription offer) {

                post(() -> setLocalDescription(offer));
            }
        }, new MediaConstraints()));
    }

    /**
     * Send a message through DataChannel.send(byte[], boolean), which is specific to our library.
     */
    void send(@NonNull byte[] data, boolean binary) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " send: length=" + data.length + " binary=" + binary);
        }

        post(() -> {
            if (mDataChannel == null || !mDataChannel.send(data, binary)) {
                failure("send failed");
            }
        });
    }

    /**
     * Send a message through the upstream DataChannel.send(Buffer).
     */
    void sendBuffer(@NonNull byte[] data, boolean binary) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " sendBuffer: length=" + data.length + " binary=" + binary);
        }

        post(() -> {
            if (mDataChannel == null || !mDataChannel.send(new DataChannel.Buffer(ByteBuffer.wrap(data), binary))) {
                failure("send buffer failed");
            }
        });
    }

    void awaitConnected() throws InterruptedException {

        await(mConnected, "the connection");
    }

    void awaitDataChannelOpen() throws InterruptedException {

        await(mDataChannelOpen, "the data channel");
    }

    void awaitRemoteTrack() throws InterruptedException {

        await(mRemoteTrack, "the remote track");
    }

    @NonNull
    Message awaitMessage() throws InterruptedException {

        final Message message = mMessages.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        checkError();
        if (message == null) {
            fail(mName + ": timeout waiting for a message");
        }
        return message;
    }

    /**
     * Get the SDP of the local description, null until it is set.
     */
    @Nullable
    String getLocalSdp() {

        return mLocalSdp.get();
    }

    /**
     * Get the number of audio RTP packets received so far, must not be called after dispose().
     */
    long getInboundAudioPackets() throws InterruptedException {

        final CountDownLatch done = new CountDownLatch(1);
        final AtomicLong packets = new AtomicLong();
        mPeerConnection.getStats(report -> {
            long count = 0;
            for (RTCStats stats : report.getStatsMap().values()) {
                if (!"inbound-rtp".equals(stats.getType())) {
                    continue;
                }
                final Map<String, Object> members = stats.getMembers();
                if (!"audio".equals(members.get("kind"))) {
                    continue;
                }
                final Object value = members.get("packetsReceived");
                if (value instanceof Number) {
                    count += ((Number) value).longValue();
                }
            }
            packets.set(count);
            done.countDown();
        });
        if (!done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            fail(mName + ": timeout waiting for the statistics");
        }
        return packets.get();
    }

    /**
     * Close and release the peer connection.  Must be called before the executor is shut down.
     */
    void dispose() throws InterruptedException {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " dispose");
        }

        final CountDownLatch done = new CountDownLatch(1);
        mExecutor.execute(() -> {
            try {
                if (mDisposed) {
                    return;
                }
                mDisposed = true;

                // Same order as PeerConnectionImpl.
                final DataChannel dataChannel = mDataChannel;
                if (dataChannel != null) {
                    mDataChannel = null;
                    dataChannel.unregisterObserver();
                    dataChannel.dispose();
                }
                mPeerConnection.dispose();
            } finally {
                done.countDown();
            }
        });
        if (!done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            fail(mName + ": timeout waiting for dispose");
        }
    }

    //
    // PeerConnection.Observer
    //

    @Override
    public void onSignalingChange(PeerConnection.SignalingState signalingState) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onSignalingChange: signalingState=" + signalingState);
        }
    }

    @Override
    public void onIceConnectionChange(PeerConnection.IceConnectionState iceConnectionState) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onIceConnectionChange: iceConnectionState=" + iceConnectionState);
        }
    }

    @Override
    public void onConnectionChange(PeerConnection.PeerConnectionState connectionState) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onConnectionChange: connectionState=" + connectionState);
        }

        if (connectionState == PeerConnection.PeerConnectionState.CONNECTED) {
            mConnected.countDown();
        } else if (connectionState == PeerConnection.PeerConnectionState.FAILED) {
            failure("connection failed");
        }
    }

    @Override
    public void onIceConnectionReceivingChange(boolean receiving) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onIceConnectionReceivingChange: receiving=" + receiving);
        }
    }

    @Override
    public void onIceGatheringChange(PeerConnection.IceGatheringState iceGatheringState) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onIceGatheringChange: iceGatheringState=" + iceGatheringState);
        }
    }

    @Override
    public void onIceCandidate(IceCandidate candidate) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onIceCandidate: candidate=" + candidate);
        }

        post(() -> {
            final LoopbackPeer remote = mRemote;
            if (remote != null) {
                remote.addRemoteCandidate(candidate);
            }
        });
    }

    @Override
    public void onIceCandidatesRemoved(IceCandidate[] candidates) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onIceCandidatesRemoved");
        }
    }

    @Override
    public void onDataChannel(DataChannel dataChannel) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onDataChannel: label=" + dataChannel.label());
        }

        // Register now: the messages received before an observer is registered are kept by the native channel.
        dataChannel.registerObserver(this);
        post(() -> {
            mDataChannel = dataChannel;
            checkDataChannelOpen();
        });
    }

    @Override
    public void onRenegotiationNeeded() {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onRenegotiationNeeded");
        }
    }

    @Override
    public void onTrack(RtpTransceiver transceiver) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onTrack: mediaType=" + transceiver.getMediaType());
        }

        mRemoteTrack.countDown();
    }

    //
    // DataChannel.Observer
    //

    @Override
    public void onBufferedAmountChange(long previousAmount) {
    }

    @Override
    public void onStateChange() {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onStateChange");
        }

        post(this::checkDataChannelOpen);
    }

    @Override
    public void onMessage(DataChannel.Buffer buffer) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " onMessage: length=" + buffer.data.remaining() + " binary=" + buffer.binary);
        }

        // The buffer is only valid during the call.
        final byte[] data = new byte[buffer.data.remaining()];
        buffer.data.get(data);
        mMessages.add(new Message(data, buffer.binary));
    }

    //
    // Private methods, all called from the executor thread except post(), failure(), await() and checkError().
    //

    private void setLocalDescription(@NonNull SessionDescription sessionDescription) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " setLocalDescription: type=" + sessionDescription.type);
        }

        mPeerConnection.setLocalDescription(new SdpStep("setLocalDescription") {
            @Override
            public void onSetSuccess() {

                mLocalSdp.set(sessionDescription.description);
                post(() -> {
                    final LoopbackPeer remote = mRemote;
                    if (remote != null) {
                        remote.setRemoteDescription(sessionDescription);
                    }
                });
            }
        }, sessionDescription);
    }

    private void setRemoteDescription(@NonNull SessionDescription sessionDescription) {
        if (DEBUG) {
            Log.d(LOG_TAG, mName + " setRemoteDescription: type=" + sessionDescription.type);
        }

        if (mDisposed) {

            return;
        }

        mPeerConnection.setRemoteDescription(new SdpStep("setRemoteDescription") {
            @Override
            public void onSetSuccess() {

                post(() -> {
                    mRemoteDescriptionSet = true;
                    for (IceCandidate candidate : mPendingCandidates) {
                        addCandidate(candidate);
                    }
                    mPendingCandidates.clear();

                    if (sessionDescription.type == SessionDescription.Type.OFFER) {
                        mPeerConnection.createAnswer(new SdpStep("createAnswer") {
                            @Override
                            public void onCreateSuccess(SessionDescription answer) {

                                post(() -> setLocalDescription(answer));
                            }
                        }, new MediaConstraints());
                    }
                });
            }
        }, sessionDescription);
    }

    private void addRemoteCandidate(@NonNull IceCandidate candidate) {

        if (mDisposed) {

            return;
        }

        // A candidate cannot be added before the remote description is known.
        if (mRemoteDescriptionSet) {
            addCandidate(candidate);
        } else {
            mPendingCandidates.add(candidate);
        }
    }

    private void addCandidate(@NonNull IceCandidate candidate) {

        if (!mPeerConnection.addIceCandidate(candidate)) {
            failure("addIceCandidate failed: " + candidate);
        }
    }

    private void checkDataChannelOpen() {

        final DataChannel dataChannel = mDataChannel;
        if (dataChannel != null && dataChannel.state() == DataChannel.State.OPEN) {
            mDataChannelOpen.countDown();
        }
    }

    /**
     * Run on the executor thread unless the peer is disposed.  The WebRTC threads call this from the
     * observers: an exception must not go back to the native code, including when the executor is shut down.
     */
    private void post(@NonNull Runnable runnable) {

        try {
            mExecutor.execute(() -> {
                if (mDisposed) {
                    return;
                }
                try {
                    runnable.run();
                } catch (RuntimeException exception) {
                    failure("exception: " + exception);
                }
            });
        } catch (RejectedExecutionException exception) {
            if (DEBUG) {
                Log.d(LOG_TAG, mName + " post: executor is shut down");
            }
        }
    }

    /**
     * Record the first error and wake up the test thread, which reports it.
     */
    private void failure(@NonNull String message) {
        if (DEBUG) {
            Log.e(LOG_TAG, mName + " failure: " + message);
        }

        mError.compareAndSet(null, mName + ": " + message);
        mConnected.countDown();
        mDataChannelOpen.countDown();
        mRemoteTrack.countDown();
    }

    private void await(@NonNull CountDownLatch latch, @NonNull String what) throws InterruptedException {

        final boolean done = latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        checkError();
        if (!done) {
            fail(mName + ": timeout waiting for " + what);
        }
    }

    private void checkError() {

        final String error = mError.get();
        if (error != null) {
            fail(error);
        }
    }
}
