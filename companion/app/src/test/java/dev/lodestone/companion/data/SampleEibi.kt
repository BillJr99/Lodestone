// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.data

/** Made-up season lines for the tests: no EiBi record, station or schedule is copied. */
fun sampleEibiCsv(): String = """kHz:75;Time(UTC):93;Days:59;ITU:49;Station:201;Lng:49;Target:62;Remarks:135;P:35;Start:60;Stop:60;
9600;1000-1100;Mo,We;G;Test Berlin;D;Eu;b;1;;
9610;2200-0100;Sa;G;Night owl;E;WNA;a;1;;
9620;0000-2400;;G;All day;D;Glo;c;1;;
3900;1200-1300;1.Sa;G;First Saturday;D;Eu;b;1;;
15000;1300-1400;Last7;G;Last Sunday;D;FE;a;1;;
1467;1430-1500;23Dec;D;Seasonal;D;EEu;/LTU-v;6;2810;2312
bad;1000-1100;Mo;G;Not a frequency;D;Eu;b;1;;
""".trimIndent()
