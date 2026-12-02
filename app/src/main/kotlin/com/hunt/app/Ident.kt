package com.hunt.app

import android.content.Context
import com.hunt.core.ident.Vendors

/** Android side of [Vendors]: the lists ship as app assets (identification itself lives in core HuntIdent.kt). */
fun Vendors.load(ctx: Context) = loadFrom(
    { ctx.assets.open("vendors/company_ids.txt") },
    { ctx.assets.open("vendors/oui.txt") })
