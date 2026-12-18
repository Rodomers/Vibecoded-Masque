package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        SubscriptionEntity::class,
        MasqueProfileEntity::class,
        SplitTunnelAppEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class MasqueDatabase : RoomDatabase() {
    abstract fun subscriptionDao(): SubscriptionDao
    abstract fun masqueProfileDao(): MasqueProfileDao
    abstract fun splitTunnelAppDao(): SplitTunnelAppDao

    companion object {
        @Volatile
        private var INSTANCE: MasqueDatabase? = null

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE masque_profiles ADD COLUMN protocol TEXT NOT NULL DEFAULT 'masque'")
                db.execSQL("ALTER TABLE masque_profiles ADD COLUMN protocolMetaJson TEXT NOT NULL DEFAULT ''")
            }
        }

        fun getInstance(context: Context): MasqueDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    MasqueDatabase::class.java,
                    "masque_vpn.db"
                ).addMigrations(MIGRATION_2_3)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
