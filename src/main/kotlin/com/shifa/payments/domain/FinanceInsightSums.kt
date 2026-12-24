package com.shifa.payments.domain

/** Finances › Insights aggregates of one currency (BE-R4). Collected = gross − refunded, counted in the period paid. */
data class ChannelSums(
    val channel: PaymentChannel,
    val paymentCount: Long,
    val grossMinor: Long,
    val refundedMinor: Long,
    val refundCount: Long,
) {
    val collectedMinor: Long get() = grossMinor - refundedMinor
}

/** Payments of one channel paid in trend bucket [bucket] (0 = the bucket that starts on the period's first day). */
data class TrendCell(val bucket: Int, val channel: PaymentChannel, val paymentCount: Long, val grossMinor: Long, val refundedMinor: Long)

data class ServiceSums(val serviceTitle: String?, val paymentCount: Long, val appCollectedMinor: Long, val clinicCollectedMinor: Long) {
    val collectedMinor: Long get() = appCollectedMinor + clinicCollectedMinor
}

data class DoctorSums(val doctorId: Long?, val doctorName: String?, val paymentCount: Long, val collectedMinor: Long)

/** Paid visits that start on ISO [weekday] (1 = Monday) at [hour], in the clinic's time zone. */
data class HeatCell(val weekday: Int, val hour: Int, val paidVisits: Long)
