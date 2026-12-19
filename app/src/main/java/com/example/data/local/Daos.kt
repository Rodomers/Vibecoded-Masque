package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SubscriptionDao {
    @Query("SELECT * FROM subscriptions ORDER BY id ASC")
    fun observeAll(): Flow<List<SubscriptionEntity>>

    @Query("SELECT * FROM subscriptions ORDER BY id ASC")
    suspend fun getAll(): List<SubscriptionEntity>

    @Query("SELECT * FROM subscriptions WHERE id = :id")
    suspend fun getById(id: Long): SubscriptionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(subscription: SubscriptionEntity): Long

    @Update
    suspend fun update(subscription: SubscriptionEntity)

    @Query("DELETE FROM subscriptions WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface MasqueProfileDao {
    @Query("SELECT * FROM masque_profiles ORDER BY CASE WHEN subscriptionId IS NULL THEN 1 ELSE 0 END ASC, subscriptionId ASC, id ASC")
    fun observeAll(): Flow<List<MasqueProfileEntity>>

    @Query("SELECT * FROM masque_profiles WHERE id = :id")
    suspend fun getById(id: Long): MasqueProfileEntity?

    @Query("SELECT * FROM masque_profiles WHERE subscriptionId = :subscriptionId ORDER BY id ASC")
    suspend fun getBySubscription(subscriptionId: Long): List<MasqueProfileEntity>

    @Query("SELECT * FROM masque_profiles ORDER BY id ASC LIMIT 1")
    suspend fun getFirst(): MasqueProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: MasqueProfileEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(profiles: List<MasqueProfileEntity>): List<Long>

    @Query("DELETE FROM masque_profiles WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM masque_profiles WHERE subscriptionId = :subscriptionId")
    suspend fun deleteBySubscription(subscriptionId: Long)

    @Query("UPDATE masque_profiles SET lastPingMs = :pingMs WHERE id = :id")
    suspend fun updatePing(id: Long, pingMs: Long?)

    @Transaction
    suspend fun replaceForSubscription(
        subscriptionId: Long,
        newProfiles: List<MasqueProfileEntity>
    ): List<Long> {
        deleteBySubscription(subscriptionId)
        return insertAll(newProfiles)
    }
}

@Dao
interface SplitTunnelAppDao {
    @Query("SELECT * FROM split_tunnel_apps ORDER BY appLabel ASC")
    fun observeAll(): Flow<List<SplitTunnelAppEntity>>

    @Query("SELECT packageName FROM split_tunnel_apps")
    suspend fun getSelectedPackages(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(app: SplitTunnelAppEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(apps: List<SplitTunnelAppEntity>)

    @Query("DELETE FROM split_tunnel_apps WHERE packageName = :packageName")
    suspend fun remove(packageName: String)

    @Query("DELETE FROM split_tunnel_apps")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceAll(apps: List<SplitTunnelAppEntity>) {
        clearAll()
        if (apps.isNotEmpty()) {
            upsertAll(apps)
        }
    }
}
