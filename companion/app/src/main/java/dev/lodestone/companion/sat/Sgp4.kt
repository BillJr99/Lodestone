// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Ported from Ferrite; its Required Notice and licence stay in LICENSE.md at the repository root.
package dev.lodestone.companion.sat

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One element set as CelesTrak publishes it (OMM or a TLE), in the units it uses: degrees, revolutions a day, B* in
 * 1 / earth radii. [epochMicros] is UTC microseconds since 1970. [norad] can be above 99999 (CelesTrak's JSON keeps
 * those; a TLE spells them in Alpha-5).
 */
data class OrbitElements(
    val norad: Int,
    val name: String,
    val epochMicros: Long,
    val inclDeg: Double,
    val raanDeg: Double,
    val ecc: Double,
    val argpDeg: Double,
    val maDeg: Double,
    val meanMotion: Double,
    val bstar: Double,
) {
    val epochUnix: Double get() = epochMicros / 1e6
    /** Orbital period in minutes. */
    val periodMin: Double get() = 1440.0 / meanMotion
    /** SGP4's deep-space branch (SDP4) starts at 225 minutes; neither this app nor the radio predicts those. */
    val deepSpace: Boolean get() = periodMin >= 225.0
    /** Age in whole days at UTC [nowUnix]. */
    fun ageDays(nowUnix: Long): Long = ((nowUnix - epochMicros / 1_000_000).coerceAtLeast(0)) / 86_400
}

/** A geopotential's constants (Vallado's `getgravconst`). WGS-84 is what the radio's firmware uses. */
enum class Grav(val mu: Double, val re: Double, val j2: Double, val j3: Double, val j4: Double) {
    WGS72(398600.8, 6378.135, 0.001082616, -0.00000253881, -0.00000165597),
    WGS84(398600.5, 6378.137, 0.00108262998905, -0.00000253215306, -0.00000161098761);

    val xke: Double get() = 60.0 / sqrt(re * re * re / mu)
    val j3oj2: Double get() = j3 / j2
}

/** A position (km) and velocity (km/s) in the TEME frame SGP4 works in. */
data class TemeState(val r: DoubleArray, val v: DoubleArray)

class Sgp4Exception(msg: String) : Exception(msg)

/**
 * Near-Earth SGP4 in double precision: Vallado's `sgp4init` and `sgp4` ("Revisiting Spacetrack Report #3", 2006),
 * the near-Earth branch only, as the radio's own predictor (crates/ferrite-core/src/sat/sgp4.rs) has it. Written for
 * this app from the published algorithm; the tests hold it to Vallado's verification satellite 00005 and to the
 * `sgp4` package's WGS-84 numbers.
 */
class Sgp4(el: OrbitElements, private val g: Grav = Grav.WGS84) {
    private val epochMicros = el.epochMicros
    private val ecco = el.ecc
    private val inclo = Math.toRadians(el.inclDeg)
    private val nodeo = Math.toRadians(el.raanDeg)
    private val argpo = Math.toRadians(el.argpDeg)
    private val mo = Math.toRadians(el.maDeg)
    private val bstar = el.bstar
    private val no: Double
    private val isimp: Boolean
    private val con41: Double
    private val x1mth2: Double
    private val x7thm1: Double
    private val cc1: Double
    private val cc4: Double
    private val cc5: Double
    private val d2: Double
    private val d3: Double
    private val d4: Double
    private val delmo: Double
    private val eta: Double
    private val argpdot: Double
    private val omgcof: Double
    private val sinmao: Double
    private val t2cof: Double
    private val t3cof: Double
    private val t4cof: Double
    private val t5cof: Double
    private val xlcof: Double
    private val aycof: Double
    private val xmcof: Double
    private val nodecf: Double
    private val mdot: Double
    private val nodedot: Double

    init {
        val noKozai = el.meanMotion * 2.0 * PI / 1440.0
        if (noKozai <= 0.0 || ecco < 0.0 || ecco >= 1.0) throw Sgp4Exception("elements out of range")
        if (2.0 * PI / noKozai >= 225.0) throw Sgp4Exception("deep space (period of 225 minutes or more)")
        val x2o3 = 2.0 / 3.0
        val re = g.re
        val ss = 78.0 / re + 1.0
        val qzms2t = ((120.0 - 78.0) / re).pow(4)
        // initl
        val eccsq = ecco * ecco
        val omeosq = 1.0 - eccsq
        val rteosq = sqrt(omeosq)
        val cosio = cos(inclo)
        val cosio2 = cosio * cosio
        val ak = (g.xke / noKozai).pow(x2o3)
        val d1 = 0.75 * g.j2 * (3.0 * cosio2 - 1.0) / (rteosq * omeosq)
        var del = d1 / (ak * ak)
        val adel = ak * (1.0 - del * del - del * (1.0 / 3.0 + 134.0 * del * del / 81.0))
        del = d1 / (adel * adel)
        no = noKozai / (1.0 + del)
        val ao = (g.xke / no).pow(x2o3)
        val sinio = sin(inclo)
        val po = ao * omeosq
        val con42 = 1.0 - 5.0 * cosio2
        con41 = -con42 - cosio2 - cosio2
        val posq = po * po
        val rp = ao * (1.0 - ecco)
        // sgp4init
        isimp = rp < 220.0 / re + 1.0
        var sfour = ss
        var qzms24 = qzms2t
        val perige = (rp - 1.0) * re
        if (perige < 156.0) {
            sfour = perige - 78.0
            if (perige < 98.0) sfour = 20.0
            qzms24 = ((120.0 - sfour) / re).pow(4)
            sfour = sfour / re + 1.0
        }
        val pinvsq = 1.0 / posq
        val tsi = 1.0 / (ao - sfour)
        eta = ao * ecco * tsi
        val etasq = eta * eta
        val eeta = ecco * eta
        val psisq = abs(1.0 - etasq)
        val coef = qzms24 * tsi.pow(4)
        val coef1 = coef / psisq.pow(3.5)
        val cc2 = coef1 * no * (ao * (1.0 + 1.5 * etasq + eeta * (4.0 + etasq)) +
            0.375 * g.j2 * tsi / psisq * con41 * (8.0 + 3.0 * etasq * (8.0 + etasq)))
        cc1 = bstar * cc2
        val cc3 = if (ecco > 1.0e-4) -2.0 * coef * tsi * g.j3oj2 * no * sinio / ecco else 0.0
        x1mth2 = 1.0 - cosio2
        cc4 = 2.0 * no * coef1 * ao * omeosq * (eta * (2.0 + 0.5 * etasq) + ecco * (0.5 + 2.0 * etasq) -
            g.j2 * tsi / (ao * psisq) * (-3.0 * con41 * (1.0 - 2.0 * eeta + etasq * (1.5 - 0.5 * eeta)) +
                0.75 * x1mth2 * (2.0 * etasq - eeta * (1.0 + etasq)) * cos(2.0 * argpo)))
        cc5 = 2.0 * coef1 * ao * omeosq * (1.0 + 2.75 * (etasq + eeta) + eeta * etasq)
        val cosio4 = cosio2 * cosio2
        val temp1 = 1.5 * g.j2 * pinvsq * no
        val temp2 = 0.5 * temp1 * g.j2 * pinvsq
        val temp3 = -0.46875 * g.j4 * pinvsq * pinvsq * no
        mdot = no + 0.5 * temp1 * rteosq * con41 + 0.0625 * temp2 * rteosq * (13.0 - 78.0 * cosio2 + 137.0 * cosio4)
        argpdot = -0.5 * temp1 * con42 + 0.0625 * temp2 * (7.0 - 114.0 * cosio2 + 395.0 * cosio4) +
            temp3 * (3.0 - 36.0 * cosio2 + 49.0 * cosio4)
        val xhdot1 = -temp1 * cosio
        nodedot = xhdot1 + (0.5 * temp2 * (4.0 - 19.0 * cosio2) + 2.0 * temp3 * (3.0 - 7.0 * cosio2)) * cosio
        omgcof = bstar * cc3 * cos(argpo)
        xmcof = if (ecco > 1.0e-4) -x2o3 * coef * bstar / eeta else 0.0
        nodecf = 3.5 * omeosq * xhdot1 * cc1
        t2cof = 1.5 * cc1
        xlcof = if (abs(cosio + 1.0) > 1.5e-12) -0.25 * g.j3oj2 * sinio * (3.0 + 5.0 * cosio) / (1.0 + cosio)
        else -0.25 * g.j3oj2 * sinio * (3.0 + 5.0 * cosio) / 1.5e-12
        aycof = -0.5 * g.j3oj2 * sinio
        delmo = (1.0 + eta * cos(mo)).pow(3)
        sinmao = sin(mo)
        x7thm1 = 7.0 * cosio2 - 1.0
        if (!isimp) {
            val cc1sq = cc1 * cc1
            d2 = 4.0 * ao * tsi * cc1sq
            val temp = d2 * tsi * cc1 / 3.0
            d3 = (17.0 * ao + sfour) * temp
            d4 = 0.5 * temp * ao * tsi * (221.0 * ao + 31.0 * sfour) * cc1
            t3cof = d2 + 2.0 * cc1sq
            t4cof = 0.25 * (3.0 * d3 + cc1 * (12.0 * d2 + 10.0 * cc1sq))
            t5cof = 0.2 * (3.0 * d4 + 12.0 * cc1 * d3 + 6.0 * d2 * d2 + 15.0 * cc1sq * (2.0 * d2 + cc1sq))
        } else {
            d2 = 0.0; d3 = 0.0; d4 = 0.0; t3cof = 0.0; t4cof = 0.0; t5cof = 0.0
        }
    }

    /** The state at UTC [unix] (seconds since 1970, fractions allowed). */
    fun at(unix: Double): TemeState = propagate((unix - epochMicros / 1e6) / 60.0)

    /** The state [t] minutes after the epoch. */
    fun propagate(t: Double): TemeState {
        val twopi = 2.0 * PI
        val x2o3 = 2.0 / 3.0
        val vkmpersec = g.re * g.xke / 60.0
        val xmdf = mo + mdot * t
        val argpdf = argpo + argpdot * t
        val nodedf = nodeo + nodedot * t
        var argpm = argpdf
        var mm = xmdf
        val t2 = t * t
        var nodem = nodedf + nodecf * t2
        var tempa = 1.0 - cc1 * t
        var tempe = bstar * cc4 * t
        var templ = t2cof * t2
        if (!isimp) {
            val delomg = omgcof * t
            val delm = xmcof * ((1.0 + eta * cos(xmdf)).pow(3) - delmo)
            val temp = delomg + delm
            mm = xmdf + temp
            argpm = argpdf - temp
            val t3 = t2 * t
            val t4 = t3 * t
            tempa = tempa - d2 * t2 - d3 * t3 - d4 * t4
            tempe += bstar * cc5 * (sin(mm) - sinmao)
            templ = templ + t3cof * t3 + t4 * (t4cof + t * t5cof)
        }
        val am = (g.xke / no).pow(x2o3) * tempa * tempa
        val nm = g.xke / am.pow(1.5)
        var em = ecco - tempe
        if (em >= 1.0 || em < -0.001 || am < 0.95) throw Sgp4Exception("the orbit has decayed or the elements are too old")
        if (em < 1.0e-6) em = 1.0e-6
        mm += no * templ
        var xlm = mm + argpm + nodem
        nodem %= twopi
        argpm %= twopi
        xlm %= twopi
        mm = (xlm - argpm - nodem) % twopi
        val sinip = sin(inclo)
        val cosip = cos(inclo)
        // long-period periodics
        val axnl = em * cos(argpm)
        var temp = 1.0 / (am * (1.0 - em * em))
        val aynl = em * sin(argpm) + temp * aycof
        val xl = mm + argpm + nodem + temp * xlcof * axnl
        // Kepler's equation
        val u = (xl - nodem) % twopi
        var eo1 = u
        var tem5 = 9999.9
        var ktr = 1
        var sineo1 = 0.0
        var coseo1 = 0.0
        while (abs(tem5) >= 1.0e-12 && ktr <= 10) {
            sineo1 = sin(eo1)
            coseo1 = cos(eo1)
            tem5 = 1.0 - coseo1 * axnl - sineo1 * aynl
            tem5 = (u - aynl * coseo1 + axnl * sineo1 - eo1) / tem5
            if (abs(tem5) >= 0.95) tem5 = if (tem5 > 0.0) 0.95 else -0.95
            eo1 += tem5
            ktr++
        }
        // short-period preliminary quantities
        val ecose = axnl * coseo1 + aynl * sineo1
        val esine = axnl * sineo1 - aynl * coseo1
        val el2 = axnl * axnl + aynl * aynl
        val pl = am * (1.0 - el2)
        if (pl < 0.0) throw Sgp4Exception("semi-latus rectum below zero")
        val rl = am * (1.0 - ecose)
        val rdotl = sqrt(am) * esine / rl
        val rvdotl = sqrt(pl) / rl
        val betal = sqrt(1.0 - el2)
        temp = esine / (1.0 + betal)
        val sinu = am / rl * (sineo1 - aynl - axnl * temp)
        val cosu = am / rl * (coseo1 - axnl + aynl * temp)
        var su = atan2(sinu, cosu)
        val sin2u = (cosu + cosu) * sinu
        val cos2u = 1.0 - 2.0 * sinu * sinu
        temp = 1.0 / pl
        val temp1 = 0.5 * g.j2 * temp
        val temp2 = temp1 * temp
        // short-period periodics
        val mrt = rl * (1.0 - 1.5 * temp2 * betal * con41) + 0.5 * temp1 * x1mth2 * cos2u
        su -= 0.25 * temp2 * x7thm1 * sin2u
        val xnode = nodem + 1.5 * temp2 * cosip * sin2u
        val xinc = inclo + 1.5 * temp2 * cosip * sinip * cos2u
        val mvt = rdotl - nm * temp1 * x1mth2 * sin2u / g.xke
        val rvdot = rvdotl + nm * temp1 * (x1mth2 * cos2u + 1.5 * con41) / g.xke
        if (mrt < 1.0) throw Sgp4Exception("the satellite has decayed")
        val sinsu = sin(su); val cossu = cos(su)
        val snod = sin(xnode); val cnod = cos(xnode)
        val sini = sin(xinc); val cosi = cos(xinc)
        val xmx = -snod * cosi
        val xmy = cnod * cosi
        val ux = xmx * sinsu + cnod * cossu
        val uy = xmy * sinsu + snod * cossu
        val uz = sini * sinsu
        val vx = xmx * cossu - cnod * sinsu
        val vy = xmy * cossu - snod * sinsu
        val vz = sini * cossu
        val k = mrt * g.re
        return TemeState(
            doubleArrayOf(k * ux, k * uy, k * uz),
            doubleArrayOf((mvt * ux + rvdot * vx) * vkmpersec, (mvt * uy + rvdot * vy) * vkmpersec, (mvt * uz + rvdot * vz) * vkmpersec),
        )
    }
}
