package dev.sonata.android.ui.i18n

interface SonataThemesProperties : SonataStringSections {
    val themeBasicName: String get() = themes.themeBasicName
    val themeCrimsonShort: String get() = themes.themeCrimsonShort
    val themeCrimsonDesc: String get() = themes.themeCrimsonDesc
    val themeMaterial3Short: String get() = themes.themeMaterial3Short
    val themeMaterial3Desc: String get() = themes.themeMaterial3Desc
    val materialDynamicColor: String get() = themes.materialDynamicColor
    val materialDynamicColorDesc: String get() = themes.materialDynamicColorDesc
    val greetingMorning: String get() = themes.greetingMorning
    val greetingAfternoon: String get() = themes.greetingAfternoon
    val greetingEvening: String get() = themes.greetingEvening
    val exploreSegmentExplore: String get() = themes.exploreSegmentExplore
    val exploreSegmentRadio: String get() = themes.exploreSegmentRadio
    val featuredLabel: String get() = themes.featuredLabel
}
