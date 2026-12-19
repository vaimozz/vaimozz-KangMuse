package com.kangmuse.app

import android.app.Application
import com.kangmuse.app.data.Store
import com.kangmuse.app.vpn.VpnManager

class KangMuseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        VpnManager.init(this)
        com.kangmuse.app.talk.TalkWorker.schedule(this)
    }
}
