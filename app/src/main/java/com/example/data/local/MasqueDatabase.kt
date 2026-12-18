package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        SubscriptionEntity::class,
        MasqueProfileEntity::class,
        SplitTunnelAppEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class MasqueDatabase : RoomDatabase() {
    abstract fun subscriptionDao(): SubscriptionDao
    abstract fun masqueProfileDao(): MasqueProfileDao
    abstract fun splitTunnelAppDao(): SplitTunnelAppDao

    companion object {
        @Volatile
        private var INSTANCE: MasqueDatabase? = null

        fun getInstance(context: Context): MasqueDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    MasqueDatabase::class.java,
                    "masque_vpn.db"
                ).fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
