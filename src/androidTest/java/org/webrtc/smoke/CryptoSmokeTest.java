/*
 *  Copyright (c) 2026 twinlife SA.
 *  SPDX-License-Identifier: AGPL-3.0-only
 *
 *  Contributors:
 *   Romain Kolb (romain.kolb@skyrock.com)
 */

package org.webrtc.smoke;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.twinlife.twinlife.crypto.CryptoBox;
import org.twinlife.twinlife.crypto.CryptoKey;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

/**
 * Smoke tests of the twinlife crypto part of libjingle_peerconnection_so.so (CryptoKey and CryptoBox),
 * with the call sequences of CryptoServiceImpl.
 */
@RunWith(AndroidJUnit4.class)
public class CryptoSmokeTest {
    private static final String LOG_TAG = "CryptoSmokeTest";
    private static final boolean DEBUG = false;

    private static final long NONCE_SEQUENCE = 1;

    // Room for the AEAD tag in the encrypted buffer, as in CryptoServiceImpl.
    private static final int ENCRYPT_OVERHEAD = 64;

    @BeforeClass
    public static void setUpClass() {

        SmokeTestSupport.initializeWebRtc();
    }

    @Test
    public void signEd25519() {

        signAndVerify(CryptoKey.Kind.ED25519);
    }

    @Test
    public void signEcdsa() {

        signAndVerify(CryptoKey.Kind.ECDSA);
    }

    /**
     * Encryption between two key pairs: the secret is derived from our private key and the peer public key.
     */
    @Test
    public void encryptWithKeyPairs() {
        if (DEBUG) {
            Log.d(LOG_TAG, "encryptWithKeyPairs");
        }

        final CryptoKey senderKey = CryptoKey.create(CryptoKey.Kind.X25519);
        final CryptoKey receiverKey = CryptoKey.create(CryptoKey.Kind.X25519);
        assertNotNull(senderKey);
        assertNotNull(receiverKey);
        final CryptoKey senderPublicKey = importPublicKey(CryptoKey.Kind.X25519, senderKey);
        final CryptoKey receiverPublicKey = importPublicKey(CryptoKey.Kind.X25519, receiverKey);
        final CryptoBox encryptBox = CryptoBox.create(CryptoBox.Kind.AES_GCM);
        final CryptoBox decryptBox = CryptoBox.create(CryptoBox.Kind.AES_GCM);
        assertNotNull(encryptBox);
        assertNotNull(decryptBox);
        try {
            final byte[] salt = randomBytes(CryptoBox.KEY_LENGTH, 2);
            assertEquals(1, encryptBox.bind(true, senderKey, receiverPublicKey, salt));
            assertEquals(1, decryptBox.bind(false, receiverKey, senderPublicKey, salt));

            encryptAndDecrypt(encryptBox, decryptBox);

            encryptBox.unbind();
            decryptBox.unbind();
        } finally {
            encryptBox.dispose();
            decryptBox.dispose();
            senderPublicKey.dispose();
            receiverPublicKey.dispose();
            senderKey.dispose();
            receiverKey.dispose();
        }
    }

    /**
     * Encryption with a shared secret, as used for the encrypted streams.
     */
    @Test
    public void encryptWithSecret() {
        if (DEBUG) {
            Log.d(LOG_TAG, "encryptWithSecret");
        }

        final byte[] secret = randomBytes(CryptoBox.KEY_LENGTH, 3);
        for (CryptoBox.Kind kind : CryptoBox.Kind.values()) {
            final CryptoBox encryptBox = CryptoBox.create(kind);
            final CryptoBox decryptBox = CryptoBox.create(kind);
            assertNotNull(encryptBox);
            assertNotNull(decryptBox);
            try {
                assertEquals("bind failed for " + kind, 1, encryptBox.bind(secret));
                assertEquals("bind failed for " + kind, 1, decryptBox.bind(secret));

                encryptAndDecrypt(encryptBox, decryptBox);

                encryptBox.unbind();
                decryptBox.unbind();
            } finally {
                encryptBox.dispose();
                decryptBox.dispose();
            }
        }
    }

    //
    // Private methods
    //

    private static void signAndVerify(@NonNull CryptoKey.Kind kind) {
        if (DEBUG) {
            Log.d(LOG_TAG, "signAndVerify: kind=" + kind);
        }

        final CryptoKey key = CryptoKey.create(kind);
        assertNotNull(key);
        final CryptoKey publicKey = importPublicKey(kind, key);
        try {
            assertTrue(key.isValid());

            final byte[] data = "smoke test content".getBytes(StandardCharsets.UTF_8);
            final byte[] buffer = new byte[CryptoKey.MAX_SIG_LENGTH];
            final int length = key.sign(data, buffer, false);
            assertTrue("sign failed with " + length, length > 0);
            final byte[] signature = Arrays.copyOf(buffer, length);

            assertEquals(1, publicKey.verify(data, signature, false));

            // A different content must not match the signature.
            data[0] ^= 0x01;
            assertNotEquals(1, publicKey.verify(data, signature, false));
        } finally {
            publicKey.dispose();
            key.dispose();
        }
    }

    /**
     * Give the public part of a key pair as the peer receives it.
     */
    @NonNull
    private static CryptoKey importPublicKey(@NonNull CryptoKey.Kind kind, @NonNull CryptoKey key) {

        final byte[] rawPublicKey = key.getPublicKey(false);
        assertNotNull(rawPublicKey);
        final CryptoKey publicKey = CryptoKey.importPublicKey(kind, rawPublicKey, false);
        assertNotNull(publicKey);
        return publicKey;
    }

    private static void encryptAndDecrypt(@NonNull CryptoBox encryptBox, @NonNull CryptoBox decryptBox) {

        final byte[] data = randomBytes(1000, 4);
        final byte[] auth = randomBytes(12, 5);

        final byte[] buffer = new byte[auth.length + data.length + ENCRYPT_OVERHEAD];
        final int encryptedLength = encryptBox.encryptAEAD(NONCE_SEQUENCE, data, data.length, auth, buffer);
        assertTrue("encryptAEAD failed with " + encryptedLength, encryptedLength > auth.length + data.length);
        final byte[] encrypted = Arrays.copyOf(buffer, encryptedLength);

        // The authenticated part is in clear at the beginning, the data must not be.
        assertArrayEquals(auth, Arrays.copyOf(encrypted, auth.length));
        assertFalse("the data is not encrypted",
                Arrays.equals(data, Arrays.copyOfRange(encrypted, auth.length, auth.length + data.length)));

        final byte[] decrypted = new byte[encrypted.length];
        final int decryptedLength = decryptBox.decryptAEAD(NONCE_SEQUENCE, encrypted, auth.length, decrypted);
        assertEquals(data.length, decryptedLength);
        assertArrayEquals(data, Arrays.copyOf(decrypted, decryptedLength));

        // A modified content must be rejected.
        encrypted[encrypted.length - 1] ^= 0x01;
        assertTrue("a modified content was accepted",
                decryptBox.decryptAEAD(NONCE_SEQUENCE, encrypted, auth.length, new byte[encrypted.length]) <= 0);
    }

    @NonNull
    private static byte[] randomBytes(int length, long seed) {

        final byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }
}
