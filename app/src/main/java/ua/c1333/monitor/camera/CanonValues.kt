package ua.c1333.monitor.camera

/** Таблицы кодов свойств Canon EOS (PTP). Шаг 8 единиц = 1 стоп. */
object CanonValues {

    val ISO: Map<Int, String> = linkedMapOf(
        0x00 to "Auto", 0x28 to "6", 0x30 to "12", 0x38 to "25", 0x40 to "50",
        0x43 to "64", 0x45 to "80", 0x48 to "100", 0x4b to "125", 0x4d to "160",
        0x50 to "200", 0x53 to "250", 0x55 to "320", 0x58 to "400", 0x5b to "500",
        0x5d to "640", 0x60 to "800", 0x63 to "1000", 0x65 to "1250", 0x68 to "1600",
        0x6b to "2000", 0x6d to "2500", 0x70 to "3200", 0x73 to "4000", 0x75 to "5000",
        0x78 to "6400", 0x7b to "8000", 0x7d to "10000", 0x80 to "12800", 0x83 to "16000",
        0x85 to "20000", 0x88 to "25600", 0x8b to "32000", 0x8d to "40000", 0x90 to "51200",
        0x93 to "64000", 0x95 to "80000", 0x98 to "102400", 0xa0 to "204800",
    )

    val SHUTTER: Map<Int, String> = linkedMapOf(
        0x0c to "Bulb", 0x10 to "30\"", 0x13 to "25\"", 0x14 to "20\"", 0x15 to "20\"",
        0x18 to "15\"", 0x1b to "13\"", 0x1c to "10\"", 0x1d to "10\"", 0x20 to "8\"",
        0x23 to "6\"", 0x24 to "6\"", 0x25 to "5\"", 0x28 to "4\"", 0x2b to "3.2\"",
        0x2c to "3\"", 0x2d to "2.5\"", 0x30 to "2\"", 0x33 to "1.6\"", 0x34 to "1.5\"",
        0x35 to "1.3\"", 0x38 to "1\"", 0x3b to "0.8\"", 0x3c to "0.7\"", 0x3d to "0.6\"",
        0x40 to "0.5\"", 0x43 to "0.4\"", 0x44 to "0.3\"", 0x45 to "0.3\"", 0x48 to "1/4",
        0x4b to "1/5", 0x4c to "1/6", 0x4d to "1/6", 0x50 to "1/8", 0x53 to "1/10",
        0x54 to "1/10", 0x55 to "1/13", 0x58 to "1/15", 0x5b to "1/20", 0x5c to "1/20",
        0x5d to "1/25", 0x60 to "1/30", 0x63 to "1/40", 0x64 to "1/45", 0x65 to "1/50",
        0x68 to "1/60", 0x6b to "1/80", 0x6c to "1/90", 0x6d to "1/100", 0x70 to "1/125",
        0x73 to "1/160", 0x74 to "1/180", 0x75 to "1/200", 0x78 to "1/250", 0x7b to "1/320",
        0x7c to "1/350", 0x7d to "1/400", 0x80 to "1/500", 0x83 to "1/640", 0x84 to "1/750",
        0x85 to "1/800", 0x88 to "1/1000", 0x8b to "1/1250", 0x8c to "1/1500", 0x8d to "1/1600",
        0x90 to "1/2000", 0x93 to "1/2500", 0x94 to "1/3000", 0x95 to "1/3200", 0x98 to "1/4000",
        0x9b to "1/5000", 0x9c to "1/6000", 0x9d to "1/6400", 0xa0 to "1/8000",
        0xa3 to "1/10000", 0xa5 to "1/12800", 0xa8 to "1/16000",
    )

    val APERTURE: Map<Int, String> = linkedMapOf(
        0x08 to "1.0", 0x0b to "1.1", 0x0c to "1.2", 0x0d to "1.2", 0x10 to "1.4",
        0x13 to "1.6", 0x14 to "1.8", 0x15 to "1.8", 0x18 to "2.0", 0x1b to "2.2",
        0x1c to "2.5", 0x1d to "2.5", 0x20 to "2.8", 0x23 to "3.2", 0x24 to "3.5",
        0x25 to "3.5", 0x28 to "4.0", 0x2b to "4.5", 0x2c to "4.5", 0x2d to "5.0",
        0x30 to "5.6", 0x33 to "6.3", 0x34 to "6.7", 0x35 to "7.1", 0x38 to "8.0",
        0x3b to "9.0", 0x3c to "9.5", 0x3d to "10", 0x40 to "11", 0x43 to "13",
        0x44 to "13", 0x45 to "14", 0x48 to "16", 0x4b to "18", 0x4c to "19",
        0x4d to "20", 0x50 to "22", 0x53 to "25", 0x54 to "27", 0x55 to "29",
        0x58 to "32", 0x5b to "36", 0x5c to "38", 0x5d to "40", 0x60 to "45",
    )

    val WB: Map<Int, String> = linkedMapOf(
        0 to "Авто", 23 to "Авто (белый)", 1 to "Дневной свет", 8 to "Тень", 2 to "Облачно",
        3 to "Лампы накаливания", 4 to "Флуоресцент", 5 to "Вспышка", 6 to "Ручной",
        9 to "Цвет. темп. (K)",
    )

    const val WB_KELVIN = 9

    fun label(prop: CamProp, raw: Int): String {
        val s = when (prop) {
            CamProp.ISO -> ISO[raw]
            CamProp.SHUTTER -> SHUTTER[raw]
            CamProp.APERTURE -> APERTURE[raw]?.let { "F$it" }
            CamProp.WB -> WB[raw]
            CamProp.KELVIN -> if (raw in 1000..20000) "${raw}K" else null
        }
        return s ?: "0x%X".format(raw)
    }
}
