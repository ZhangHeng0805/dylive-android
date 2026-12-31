package cn.zhangheng.livemonitor

import android.app.Application
import cn.zhangheng.livemonitor.core.UsageReporter

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        // 使用统计在后台线程跑：拉 config.json 拿接口地址 + 报一条「启动」，不挡冷启动
        UsageReporter.onProcessStart()
    }

    companion object {
        private lateinit var instance: App

        fun ctx(): App = instance
    }
}
