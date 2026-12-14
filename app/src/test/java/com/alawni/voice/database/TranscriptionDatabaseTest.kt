package com.alawni.voice.database

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TranscriptionDatabaseTest {

  private lateinit var db: AlawniDatabase
  private lateinit var repo: TranscriptionRepository

  @Before
  fun setUp() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    db = Room.inMemoryDatabaseBuilder(context, AlawniDatabase::class.java)
      .allowMainThreadQueries()
      .build()
    repo = TranscriptionRepository(db.transcriptionDao())
  }

  @After
  fun tearDown() {
    db.close()
  }

  @Test
  fun `insert, search, export TXT, and delete transcriptions work offline`() = runTest {
    val id1 = repo.saveTranscription("السلام عليكم ورحمة الله", "ar", 3500L, "Whisper Base")
    val id2 = repo.saveTranscription("Selamat pagi dunia", "id", 2100L, "Whisper Base")

    val all = repo.allTranscriptions.first()
    assertEquals(2, all.size)

    val filtered = repo.search("السلام").first()
    assertEquals(1, filtered.size)
    assertEquals(id1, filtered.first().id)

    val txt = repo.formatAsTxtExport(all)
    assertTrue(txt.contains("ALAWNI VOICE"))
    assertTrue(txt.contains("السلام عليكم ورحمة الله"))
    assertTrue(txt.contains("Selamat pagi dunia"))

    repo.deleteById(id2)
    assertEquals(1, repo.allTranscriptions.first().size)

    repo.clearAll()
    assertEquals(0, repo.allTranscriptions.first().size)
  }
}
