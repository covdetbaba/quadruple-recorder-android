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

/** About and license: version, copyright, the license in short and in full, third-party notices, links. */
class AboutActivity : Activity() {
    companion object {
        const val REPO = "https://github.com/covdetbaba/triple-recorder-android"
        const val COPYRIGHT = "© 2026 Jovdat Babazade. All rights reserved."
        const val LICENSE_SHORT = "Proprietary software. No use, copying, modification or distribution without the " +
            "author's written permission. Data you record belong to you."

        /** The terms in full, in plain words. */
        val TERMS = """
            Triple Recorder
            Copyright © 2026 Jovdat Babazade. All rights reserved.

            1. Ownership. The app, its source code, its documents and its look belong to the author. Having a copy of the app or of its code grants no license.

            2. Use. Using, copying, changing, publishing or passing on the app or its code needs the author's written permission. A permission covers only what it names.

            3. Your data. The recordings you make belong to you. The app keeps them on this phone and sends nothing anywhere: it has no internet access. You decide whom you share them with.

            4. No warranty. The app is provided "as is", without warranty of any kind. Check your recordings before you rely on them. As far as the law allows, the author is not liable for any loss or damage that comes from using the app.

            5. Third-party parts. The Yost Labs 3-Space API is used under the MIT License (see its notice). Yost Labs, 3-Space and COLMI are names of their owners; this app is not made or endorsed by them.

            6. Contact. Ask the author for permission through the GitHub repository.
        """.trimIndent()

        /** The notice the MIT License asks to keep with the Yost Labs 3-Space API (yostlabs 2026.10.27). */
        val MIT_YOST = """
            MIT License

            Copyright (c) 2025 Yost Labs Inc.

            Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

            The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

            THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
        """.trimIndent()
    }

    private lateinit var kit: Kit
    private lateinit var snack: Snack
    private var appliedDark = true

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
        for ((i, c) in listOf(Pal.YOST, Pal.RING, Pal.PHONE).withIndex())
            dots.addView(View(this).apply { background = kit.rounded(c, 5) }, kit.lp(px(10), px(10)).apply { if (i > 0) marginStart = px(6) })
        hero.addView(dots)
        hero.addView(kit.title("Triple Recorder", 24f).apply { setPadding(0, px(12), 0, 0) })
        hero.addView(kit.text(13f, Pal.TEXT2, Faces.MONO).apply {
            text = "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})" + (if (BuildConfig.DEBUG) " · debug build" else "")
            setPadding(0, px(6), 0, 0)
        })
        hero.addView(kit.text(13.5f, Pal.TEXT2).apply {
            text = "One Record button for 13 Yost IMUs, a COLMI ring and this phone's own sensors, on one clock."
            setPadding(0, px(10), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        page.addView(hero)

        //license
        val lic = section(page, "License", Pal.MINT)
        lic.addView(kit.text(14.5f, Pal.TEXT, Faces.TITLE).apply { text = COPYRIGHT; setPadding(0, px(12), 0, 0) })
        lic.addView(kit.text(13.5f, Pal.TEXT2).apply { text = LICENSE_SHORT; setPadding(0, px(8), 0, 0); setLineSpacing(kit.pxf(2), 1f) })
        lic.addView(kit.pill("Read the full terms", Pal.MINT) { longText("License terms", TERMS) }, kit.lp(kit.wrap, kit.wrap).apply { topMargin = px(14) })

        //data
        val data = section(page, "Your data", Pal.PHONE)
        data.addView(kit.text(13.5f, Pal.TEXT2).apply {
            text = "Recordings stay on this phone, in Documents, until you share them. The app has no internet access and " +
                "sends nothing anywhere. Bluetooth is used only to reach the sensors and the ring; it never derives your location."
            setPadding(0, px(10), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })

        //third-party notices
        val third = section(page, "Third-party notices", Pal.YOST)
        third.addView(kit.text(14.5f, Pal.TEXT, Faces.TITLE).apply { text = "Yost Labs 3-Space API · MIT License"; setPadding(0, px(12), 0, 0) })
        third.addView(kit.text(13f, Pal.TEXT2).apply {
            text = "Used as the protocol reference for the TSS-3 sensors: commands, settings and data formats. Copyright (c) 2025 Yost Labs Inc."
            setPadding(0, px(6), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        third.addView(kit.pill("MIT License text", Pal.YOST) { longText("Yost Labs 3-Space API", MIT_YOST) }, kit.lp(kit.wrap, kit.wrap).apply { topMargin = px(12) })
        third.addView(kit.help("Yost Labs, 3-Space and COLMI are names of their owners. This app is not made or endorsed by them. " +
            "No other third-party code or library is used.").apply { setPadding(0, px(12), 0, 0) })

        //links
        page.addView(kit.linkRow(Glyph.Kind.SHARE, "Source code (private repository)", "github.com/covdetbaba/triple-recorder-android · hold to copy") {
            open(REPO)
        }.apply {
            setOnLongClickListener { copy(REPO); true }
        }, kit.lp(kit.match, kit.wrap).apply { bottomMargin = px(12) })

        page.addView(kit.text(12f, Pal.MUTED).apply {
            text = "Kotlin, no third-party libraries · Android ${Build.VERSION.RELEASE}"
            gravity = Gravity.CENTER; setPadding(0, px(6), 0, 0)
        }, kit.lp(kit.match, kit.wrap))

        snack = Snack(kit, root, 20)
        setContentView(root)
        Themes.bars(this)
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
        val t = kit.text(13f, Pal.TEXT2).apply { text = body; setLineSpacing(kit.pxf(3), 1f); setTextIsSelectable(true); setPadding(0, kit.px(4), 0, kit.px(8)) }
        kit.dialog(title, t).setPositiveButton("OK", null).show()
    }

    private fun open(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        catch (_: Exception) { copy(url); snack.show("No browser to open the link; it was copied instead.", Pal.AMBER) }
    }

    private fun copy(text: String) {
        try {
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("link", text))
            //Android 13 and later show their own "copied" note
            if (Build.VERSION.SDK_INT < 33) snack.show("Link copied.", Pal.MINT)
        } catch (_: Exception) {}
    }
}
