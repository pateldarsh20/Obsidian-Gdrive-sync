package com.obsidian.drivesync.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.LocalDate
import java.time.Period

/** Reads step counts from Health Connect (the store your step tracker writes into). */
object HealthRepo {
    private val STEPS = HealthPermission.getReadPermission(StepsRecord::class)
    /** Steps is required; history lifts Health Connect's default limit of 30 days before first grant. */
    val PERMISSIONS = setOf(STEPS, HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)

    fun sdkStatus(ctx: Context): Int = HealthConnectClient.getSdkStatus(ctx)
    fun available(ctx: Context) = sdkStatus(ctx) == HealthConnectClient.SDK_AVAILABLE
    fun client(ctx: Context): HealthConnectClient = HealthConnectClient.getOrCreate(ctx)

    suspend fun hasPermission(ctx: Context): Boolean =
        client(ctx).permissionController.getGrantedPermissions().contains(STEPS)

    /** Steps per day for the last [days] days, oldest first, ending today. */
    suspend fun hasHistory(ctx: Context): Boolean =
        client(ctx).permissionController.getGrantedPermissions().contains(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)

    suspend fun lastDays(ctx: Context, days: Int = 7): List<Pair<LocalDate, Long>> {
        val end = LocalDate.now()
        val start = end.minusDays((days - 1).toLong())
        val res = client(ctx).aggregateGroupByPeriod(
            AggregateGroupByPeriodRequest(
                metrics = setOf(StepsRecord.COUNT_TOTAL),
                timeRangeFilter = TimeRangeFilter.between(start.atStartOfDay(), end.plusDays(1).atStartOfDay()),
                timeRangeSlicer = Period.ofDays(1),
            )
        )
        val byDay = res.associate { it.startTime.toLocalDate() to (it.result[StepsRecord.COUNT_TOTAL] ?: 0L) }
        return (0 until days).map { start.plusDays(it.toLong()) }.map { it to (byDay[it] ?: 0L) }
    }
}
