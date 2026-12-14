package com.alawni.voice.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
  entities = [TranscriptionEntity::class],
  version = 1,
  exportSchema = false,
)
abstract class AlawniDatabase : RoomDatabase() {
  abstract fun transcriptionDao(): TranscriptionDao

  companion object {
    @Volatile private var instance: AlawniDatabase? = null

    fun getInstance(context: Context): AlawniDatabase =
      instance ?: synchronized(this) {
        instance ?: Room.databaseBuilder(
          context.applicationContext,
          AlawniDatabase::class.java,
          "alawni_voice_db",
        ).build().also { instance = it }
      }
  }
}
