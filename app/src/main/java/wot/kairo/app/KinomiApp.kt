package wot.kairo.app

import android.app.Application
import wot.kairo.provider.engine.KinomiHttp

class KinomiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        KinomiHttp.init(this)
    }
}
