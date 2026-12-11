/*
 *  Copyright (c) 2026 twinlife SA.
 *  SPDX-License-Identifier: AGPL-3.0-only
 *
 *  Contributors:
 *   Romain Kolb (romain.kolb@skyrock.com)
 */

package org.webrtc.smoke;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import net.sqlcipher.Cursor;
import net.sqlcipher.DatabaseErrorHandler;
import net.sqlcipher.database.SQLiteDatabase;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Smoke tests of the SQLCipher part of libjingle_peerconnection_so.so.
 */
@RunWith(AndroidJUnit4.class)
public class SQLCipherSmokeTest {
    private static final String LOG_TAG = "SQLCipherSmokeTest";
    private static final boolean DEBUG = false;

    private static final String DATABASE_NAME = "smoke-test.db";
    private static final String KEY = "smoke-test-key";
    private static final String WRONG_KEY = "wrong-key";
    private static final String PLAIN_HEADER = "SQLite format 3";

    // The default handler deletes the database file when it cannot be opened: keep it for the next step.
    private static final DatabaseErrorHandler KEEP_DATABASE = (SQLiteDatabase database) -> {
    };

    @NonNull
    private final File mDatabaseFile;

    public SQLCipherSmokeTest() {

        mDatabaseFile = SmokeTestSupport.getContext().getDatabasePath(DATABASE_NAME);
    }

    @BeforeClass
    public static void setUpClass() {

        SmokeTestSupport.initializeWebRtc();
    }

    @Before
    public void setUp() {

        final File directory = mDatabaseFile.getParentFile();
        if (directory != null && !directory.exists()) {
            assertTrue(directory.mkdirs());
        }
        deleteDatabase();
    }

    @After
    public void tearDown() {

        deleteDatabase();
    }

    @Test
    public void cipherVersion() {
        if (DEBUG) {
            Log.d(LOG_TAG, "cipherVersion");
        }

        final SQLiteDatabase database = SQLiteDatabase.openOrCreateDatabase(mDatabaseFile, KEY, null, null, KEEP_DATABASE);
        try {
            final String cipherVersion = queryString(database, "PRAGMA cipher_version");
            assertNotNull("PRAGMA cipher_version returned nothing: the library is not SQLCipher", cipherVersion);
            assertFalse(cipherVersion.isEmpty());

            assertNotNull(queryString(database, "SELECT sqlite_version()"));
        } finally {
            database.close();
        }
    }

    @Test
    public void encryptedRoundTrip() throws IOException {
        if (DEBUG) {
            Log.d(LOG_TAG, "encryptedRoundTrip");
        }

        SQLiteDatabase database = SQLiteDatabase.openOrCreateDatabase(mDatabaseFile, KEY, null, null, KEEP_DATABASE);
        try {
            database.execSQL("CREATE TABLE smoke (id INTEGER PRIMARY KEY, name TEXT NOT NULL, content BLOB)");
            database.execSQL("INSERT INTO smoke (id, name, content) VALUES (?, ?, ?)",
                    new Object[]{1L, "first", new byte[]{1, 2, 3, 4}});
            database.execSQL("INSERT INTO smoke (id, name, content) VALUES (?, ?, NULL)",
                    new Object[]{2L, "second"});
        } finally {
            database.close();
        }

        // The file on disk must not be a plain SQLite database.
        final byte[] header = new byte[PLAIN_HEADER.length()];
        try (FileInputStream inputStream = new FileInputStream(mDatabaseFile)) {
            assertEquals(header.length, inputStream.read(header));
        }
        assertNotEquals("the database is not encrypted", PLAIN_HEADER, new String(header, StandardCharsets.US_ASCII));

        // A wrong key must be rejected.
        assertThrows(RuntimeException.class,
                () -> SQLiteDatabase.openOrCreateDatabase(mDatabaseFile, WRONG_KEY, null, null, KEEP_DATABASE).close());

        // The right key gives the content back.
        database = SQLiteDatabase.openOrCreateDatabase(mDatabaseFile, KEY, null, null, KEEP_DATABASE);
        try (Cursor cursor = database.rawQuery("SELECT id, name, content FROM smoke ORDER BY id", (String[]) null)) {
            assertEquals(2, cursor.getCount());
            assertTrue(cursor.moveToNext());
            assertEquals(1L, cursor.getLong(0));
            assertEquals("first", cursor.getString(1));
            assertEquals(4, cursor.getBlob(2).length);
            assertTrue(cursor.moveToNext());
            assertEquals(2L, cursor.getLong(0));
            assertEquals("second", cursor.getString(1));
            assertTrue(cursor.isNull(2));
            assertFalse(cursor.moveToNext());
        } finally {
            database.close();
        }
    }

    //
    // Private methods
    //

    private static String queryString(@NonNull SQLiteDatabase database, @NonNull String sql) {

        try (Cursor cursor = database.rawQuery(sql, (String[]) null)) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    private void deleteDatabase() {

        final File[] files = {
                mDatabaseFile,
                new File(mDatabaseFile.getPath() + "-journal"),
                new File(mDatabaseFile.getPath() + "-wal"),
                new File(mDatabaseFile.getPath() + "-shm")
        };
        for (File file : files) {
            if (file.exists() && !file.delete()) {
                if (DEBUG) {
                    Log.w(LOG_TAG, "deleteDatabase: cannot delete " + file);
                }
            }
        }
    }
}
