package com.njm2360.epgstationtv.data

import java.util.Calendar

const val MINUTE = 60_000L
const val HOUR = 60 * MINUTE
const val DAY = 24 * HOUR

/** 正時に切り捨てる */
fun floorHour(ms: Long) = Calendar.getInstance().apply {
    timeInMillis = ms
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** その日の0時に切り捨てる */
fun dayStart(ms: Long) = Calendar.getInstance().apply {
    timeInMillis = floorHour(ms)
    set(Calendar.HOUR_OF_DAY, 0)
}.timeInMillis
