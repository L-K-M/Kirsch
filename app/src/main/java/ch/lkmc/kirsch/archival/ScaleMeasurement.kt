package ch.lkmc.kirsch.archival

enum class ScaleAuthority(val manifestValue: String) {
    CONFIRMED_DIMENSIONS("confirmed-dimensions"),
    COPLANAR_TARGET("coplanar-target"),
    ;

    companion object {
        /** Null for an absent or unrecognized record, so callers can fail closed. */
        fun fromManifestValue(value: String?): ScaleAuthority? =
            entries.firstOrNull { it.manifestValue == value }
    }
}

data class ScaleMeasurement(
    val pixelWidth: Int,
    val pixelHeight: Int,
    val physicalWidthMm: Double,
    val physicalHeightMm: Double,
    val authority: ScaleAuthority,
    val targetId: String?,
) {
    val ppiX: Double = pixelWidth * 25.4 / physicalWidthMm
    val ppiY: Double = pixelHeight * 25.4 / physicalHeightMm

    init {
        require(pixelWidth > 0 && pixelHeight > 0)
        require(physicalWidthMm.isFinite() && physicalWidthMm > 0) {
            "Physical width must be a finite number greater than zero"
        }
        require(physicalHeightMm.isFinite() && physicalHeightMm > 0) {
            "Physical height must be a finite number greater than zero"
        }
        require(ppiX.isFinite() && ppiX > 0 && ppiY.isFinite() && ppiY > 0) {
            "Physical dimensions produce an invalid sampling frequency"
        }
        require(authority != ScaleAuthority.COPLANAR_TARGET || !targetId.isNullOrBlank()) {
            "A coplanar target measurement requires a target ID"
        }
    }
}
