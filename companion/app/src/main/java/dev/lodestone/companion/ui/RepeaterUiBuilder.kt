// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import dev.lodestone.companion.data.*
import dev.lodestone.companion.protocol.Geo
import dev.lodestone.companion.protocol.RadioState

/** The repeater screens' state from the stored list, the radio's position and the chosen limits. Pure, so it is unit-tested. */
fun buildRepeaterUi(all: List<Repeater>, radio: RadioState?, params: SubsetParams, import: ImportStatus, sendStatus: String?, canSend: Boolean, listLimit: Int = 300): RepeaterUi {
    val lat = radio?.latitude; val lon = radio?.longitude
    val subset = if (lat != null && lon != null) SubsetSelector.select(all, lat, lon, params) else null
    val chosen = subset?.chosen?.map { it.repeater.key }?.toSet() ?: emptySet()
    val rows = all.map { r ->
        if (lat != null && lon != null && r.hasPosition) RepeaterRow(r, Geo.distanceKm(lat, lon, r.lat!!, r.lon!!), Geo.bearingDeg(lat, lon, r.lat, r.lon), r.key in chosen)
        else RepeaterRow(r, null, null, false)
    }.sortedWith(compareBy({ it.distanceKm ?: Double.MAX_VALUE }, { it.repeater.rxMhz })).take(listLimit)
    return RepeaterUi(all.size, all.count { it.hasPosition }, rows, params, subset, lat != null && lon != null, import, sendStatus, canSend)
}
