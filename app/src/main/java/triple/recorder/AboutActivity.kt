package triple.recorder

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * About and license: version, copyright, the license in short and in full (the repository's LICENSE, copied to
 * res/raw) with the contributors (CONTRIBUTORS.md, likewise), the third-party notices (THIRD_PARTY_NOTICES.md,
 * likewise), links.
 */
class AboutActivity : Activity() {
    companion object {
        const val REPO = "https://github.com/covdetbaba/quadruple-recorder-android"
        /** The owners (LICENSE Section 1), in the order the license names them; permission requests go to either. */
        const val OWNER = "https://github.com/covdetbaba"
        const val CO_OWNER = "https://github.com/furkan-luleci"
        const val COPYRIGHT = "© 2026 Jovdat Babazade and Furkan Luleci. All rights reserved."
        const val LICENSE_SHORT = "Proprietary software. The source code is public for reading and checking only. No use, " +
            "copying, modification or distribution without the owners' written permission. Data you record belong to you."
        /** How LICENSE section 5 asks results to be cited. */
        const val CITE = "Quadruple Recorder, J. Babazade and F. Luleci, 2026"
    }

    private lateinit var kit: Kit
    private lateinit var snack: Snack
    private lateinit var sourcesBox: LinearLayout
    private var appliedDark = true
    /** The texts from res/raw, read off the main thread. */
    @Volatile private var licenseText = ""
    @Volatile private var noticesText = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedDark = Themes.apply(this)
        super.onCreate(savedInstanceState)
        kit = Kit(this)
        val px = { v: Number -> kit.px(v) }
        val root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        val col = kit.column().apply { setPadding(px(16), px(10), px(16), 0) }
        root.addView(col, FrameLayout.LayoutParams(kit.match, kit.match))

        val header = kit.row()
        header.addView(IconButton(this, kit, Glyph.Kind.BACK, "Back", 42).apply { setOnClickListener { finish() } }, kit.lp(px(42), px(42)))
        header.addView(kit.title("About", 22f).apply { setPadding(px(14), 0, 0, 0) }, kit.lp(0, kit.wrap, 1f))
        col.addView(header)

        val page = kit.column().apply { setPadding(0, px(14), 0, px(28)) }
        col.addView(ScrollView(this).apply { addView(page); isVerticalScrollBarEnabled = false }, kit.lp(kit.match, 0, 1f))

        //the app
        val hero = kit.card(18)
        val dots = kit.row()
        for ((i, c) in listOf(Pal.YOST, Pal.RING, Pal.PHONE, Pal.WATCH).withIndex())
            dots.addView(View(this).apply { background = kit.rounded(c, 5) }, kit.lp(px(10), px(10)).apply { if (i > 0) marginStart = px(6) })
        hero.addView(dots)
        hero.addView(kit.title("Quadruple Recorder", 24f).apply { setPadding(0, px(12), 0, 0) })
        hero.addView(kit.text(13f, Pal.TEXT2, Faces.MONO).apply {
            text = "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" + (if (BuildConfig.DEBUG) " · debug build" else "")
            setPadding(0, px(6), 0, 0)
        })
        hero.addView(kit.text(13.5f, Pal.TEXT2).apply {
            text = "The application records 13 Yost inertial measurement units (IMUs), a COLMI ring, this phone's own sensors and a " +
                "Galaxy Watch, with one Record button and on one clock."
            setPadding(0, px(10), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        page.addView(hero)

        //license
        val lic = section(page, "License", Pal.MINT)
        lic.addView(kit.text(14.5f, Pal.TEXT, Faces.TITLE).apply { text = COPYRIGHT; setPadding(0, px(12), 0, 0) })
        lic.addView(kit.text(13.5f, Pal.TEXT2).apply { text = LICENSE_SHORT; setPadding(0, px(8), 0, 0); setLineSpacing(kit.pxf(2), 1f) })
        lic.addView(kit.text(13f, Pal.TEXT2).apply {
            text = "Results published with it are cited as: \"$CITE\". Permission requests are sent to the owners through GitHub."
            setPadding(0, px(8), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        lic.addView(kit.pill("Read the full license", Pal.MINT) { longText("License", licenseText) },
            kit.lp(kit.wrap, kit.wrap).apply { topMargin = px(14) })

        //data
        val data = section(page, "Your data", Pal.PHONE)
        data.addView(kit.text(13.5f, Pal.TEXT2).apply {
            text = "Recordings stay on this phone, in Documents, until the user shares them. The app has no internet access and " +
                "sends nothing anywhere. Bluetooth is used only to reach the sensors and the ring. It is never used to derive " +
                "the user's location. " +
                "The Galaxy Watch is reached through Google Play services on the phone and the watch (the Wearable Data Layer), " +
                "which carries the watch app's recording to this phone."
            setPadding(0, px(10), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })

        //third-party notices: the rows of THIRD_PARTY_NOTICES.md
        val third = section(page, "Third-party notices", Pal.YOST)
        third.addView(kit.text(13f, Pal.TEXT2).apply {
            text = "The apps are written in Kotlin on the Android Software Development Kit (SDK). The third-party code inside " +
                "the phone app and the watch app is the Kotlin " +
                "standard library and the small JetBrains annotations library on which it depends (both JetBrains, Apache " +
                "License 2.0), and the Google Play services Wearable library with the libraries on which it depends (Google: " +
                "Play services under the Android Software Development Kit License, AndroidX under the Apache License 2.0). " +
                "The apps use the Google libraries only for the link between the phone and the Galaxy Watch. The app, and " +
                "the ring firmware it expects, were written from information that the authors listed below published about the " +
                "devices. Their work remains theirs, and none of their code is copied."
            setPadding(0, px(10), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        sourcesBox = kit.column()
        third.addView(sourcesBox)
        third.addView(kit.pill("Full notices and license texts", Pal.YOST) { longText("Third-party notices", noticesText) },
            kit.lp(kit.wrap, kit.wrap).apply { topMargin = px(14) })

        //links
        page.addView(kit.linkRow(Glyph.Kind.SHARE, "Source code (public, reading only)", "github.com/covdetbaba/quadruple-recorder-android · hold to copy") {
            open(REPO)
        }.apply {
            setOnLongClickListener { copy(REPO); true }
        }, kit.lp(kit.match, kit.wrap).apply { bottomMargin = px(12) })
        page.addView(kit.linkRow(Glyph.Kind.INFO, "Ask for permission: Jovdat Babazade", "github.com/covdetbaba · hold to copy") {
            open(OWNER)
        }.apply {
            setOnLongClickListener { copy(OWNER); true }
        }, kit.lp(kit.match, kit.wrap).apply { bottomMargin = px(12) })
        page.addView(kit.linkRow(Glyph.Kind.INFO, "Ask for permission: Furkan Luleci", "github.com/furkan-luleci · hold to copy") {
            open(CO_OWNER)
        }.apply {
            setOnLongClickListener { copy(CO_OWNER); true }
        }, kit.lp(kit.match, kit.wrap).apply { bottomMargin = px(12) })

        page.addView(kit.text(12f, Pal.MUTED).apply {
            text = "Kotlin · Android ${Build.VERSION.RELEASE}"
            gravity = Gravity.CENTER; setPadding(0, px(6), 0, 0)
        }, kit.lp(kit.match, kit.wrap))

        snack = Snack(kit, root, 20)
        setContentView(root)
        Themes.bars(this)
        loadTexts()
    }

    /** Reads the license and the notices from res/raw off the main thread, then shows the list of sources. */
    private fun loadTexts() {
        val res = resources
        kotlin.concurrent.thread(name = "about") {
            fun raw(id: Int) = try { res.openRawResource(id).bufferedReader().use { it.readText() } } catch (_: Exception) { "" }
            val license = raw(R.raw.license)
            val notices = raw(R.raw.third_party_notices)
            val contributors = Notices.plain(raw(R.raw.contributors))
            //the contributors' credits are part of the license notice (LICENSE Section 7), so they follow it
            licenseText = Notices.unwrap(license).ifEmpty { "$COPYRIGHT\n\n$LICENSE_SHORT" } +
                (if (contributors.isEmpty()) "" else "\n\n* * *\n\n$contributors")
            noticesText = Notices.plain(notices).ifEmpty { "See THIRD_PARTY_NOTICES.md in the repository." }
            val sources = Notices.sources(notices)
            runOnUiThread { if (!isDestroyed) showSources(sources) }
        }
    }

    private fun showSources(list: List<Notices.Source>) {
        sourcesBox.removeAllViews()
        for (s in list) {
            val row = kit.column().apply { setPadding(0, kit.px(12), 0, 0) }
            val head = kit.row()
            head.addView(kit.text(14f, Pal.TEXT, Faces.TITLE).apply { text = s.title }, kit.lp(0, kit.wrap, 1f))
            head.addView(kit.chip(s.license, Pal.YOST), kit.lp(kit.wrap, kit.wrap).apply { marginStart = kit.px(8) })
            row.addView(head)
            if (s.usedFor.isNotEmpty()) row.addView(kit.text(12.5f, Pal.MUTED).apply {
                text = s.usedFor; setPadding(0, kit.px(4), 0, 0); setLineSpacing(kit.pxf(1.5f), 1f)
            })
            sourcesBox.addView(row)
        }
    }

    override fun onResume() {
        super.onResume()
        if (Themes.wantDark(this) != appliedDark) recreate()
    }

    private fun section(page: LinearLayout, title: String, accent: Int): LinearLayout {
        val c = kit.card(16)
        val head = kit.row()
        head.addView(View(this).apply { background = kit.rounded(accent, 4) }, kit.lp(kit.px(8), kit.px(8)).apply { marginEnd = kit.px(8) })
        head.addView(kit.title(title, 16f))
        c.addView(head)
        page.addView(c)
        return c
    }

    private fun longText(title: String, body: String) {
        if (body.isEmpty()) { snack.show("The text is still being read. Try again in a moment.", Pal.TEXT2); return }
        val t = kit.text(13f, Pal.TEXT2).apply { text = body; setLineSpacing(kit.pxf(3), 1f); setTextIsSelectable(true); setPadding(0, kit.px(4), 0, kit.px(8)) }
        kit.dialog(title, t).setPositiveButton("OK", null).show()
    }

    private fun open(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (_: Exception) { copy(url); snack.show("No browser is available to open the link. The link was copied instead.", Pal.AMBER) }
    }

    private fun copy(text: String) {
        try {
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("link", text))
            //Android 13 and later show their own "copied" note
            if (Build.VERSION.SDK_INT < 33) snack.show("Link copied.", Pal.MINT)
        } catch (_: Exception) {}
    }
}
