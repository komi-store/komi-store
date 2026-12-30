package zed.rainxch.core.presentation.personality.manga

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import org.jetbrains.compose.resources.FontResource
import zed.rainxch.core.presentation.personality.fonts.KomiFontFamily
import zed.rainxch.core.presentation.personality.fonts.KomiScript
import zed.rainxch.core.presentation.personality.model.PersonalityType
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.anton_regular
import zed.rainxch.githubstore.core.presentation.res.baloo_da_2
import zed.rainxch.githubstore.core.presentation.res.black_han_sans
import zed.rainxch.githubstore.core.presentation.res.dela_gothic_one
import zed.rainxch.githubstore.core.presentation.res.khand
import zed.rainxch.githubstore.core.presentation.res.lalezar
import zed.rainxch.githubstore.core.presentation.res.noto_sans_sc
import zed.rainxch.githubstore.core.presentation.res.oswald
import zed.rainxch.githubstore.core.presentation.res.zcool_qingke_huangyou

@Composable
fun PersonalityType.withMangaFonts(script: KomiScript): PersonalityType =
    withFamilies(
        display = mangaDisplayFamily(script),
        body = mangaBodyFamily(script),
        mono = KomiFontFamily.jetBrainsMono(),
        displayWeight = mangaDisplayWeight(script),
    )

// Oswald and Noto Sans SC are variable fonts whose default weight reads lighter than Anton.
internal fun mangaDisplayWeight(script: KomiScript): FontWeight? =
    when (script) {
        KomiScript.Cyrillic, KomiScript.HanTraditional -> FontWeight.Bold
        else -> null
    }

internal fun mangaDisplayFontResource(script: KomiScript): FontResource =
    when (script) {
        KomiScript.Latin -> Res.font.anton_regular
        KomiScript.Cyrillic -> Res.font.oswald
        KomiScript.Arabic -> Res.font.lalezar
        KomiScript.Devanagari -> Res.font.khand
        KomiScript.Bengali -> Res.font.baloo_da_2
        KomiScript.HanSimplified -> Res.font.zcool_qingke_huangyou
        KomiScript.HanTraditional -> Res.font.noto_sans_sc
        KomiScript.Japanese -> Res.font.dela_gothic_one
        KomiScript.Korean -> Res.font.black_han_sans
    }

@Composable
private fun mangaDisplayFamily(script: KomiScript): FontFamily =
    when (mangaDisplayFontResource(script)) {
        Res.font.anton_regular -> KomiFontFamily.anton()
        Res.font.oswald -> KomiFontFamily.oswald()
        Res.font.lalezar -> KomiFontFamily.lalezar()
        Res.font.khand -> KomiFontFamily.khand()
        Res.font.baloo_da_2 -> KomiFontFamily.balooDa2()
        Res.font.zcool_qingke_huangyou -> KomiFontFamily.zcoolQingKe()
        Res.font.noto_sans_sc -> KomiFontFamily.notoSansSc()
        Res.font.dela_gothic_one -> KomiFontFamily.delaGothicOne()
        Res.font.black_han_sans -> KomiFontFamily.blackHanSans()
        else -> error("Unsupported display font resource for $script")
    }

@Composable
private fun mangaBodyFamily(script: KomiScript): FontFamily =
    when (script) {
        KomiScript.Latin -> KomiFontFamily.notoSans()
        KomiScript.Cyrillic -> KomiFontFamily.notoSans()
        KomiScript.Arabic -> KomiFontFamily.notoSansArabic()
        KomiScript.Devanagari -> KomiFontFamily.notoSansDevanagari()
        KomiScript.Bengali -> KomiFontFamily.notoSansBengali()
        KomiScript.HanSimplified, KomiScript.HanTraditional -> KomiFontFamily.notoSansSc()
        KomiScript.Japanese -> KomiFontFamily.notoSansJp()
        KomiScript.Korean -> KomiFontFamily.notoSansKr()
    }
