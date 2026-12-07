package dev.doppler.speed

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** 简洁设置页：模式、定位级别、记录、显示/提醒、模拟测试 */
class SettingsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        tvModeHint = findViewById(R.id.tvModeHint)
        val rgMode = findViewById<android.widget.RadioGroup>(R.id.rgMode)
        val map = mapOf(
            TravelMode.AUTO to R.id.rbAuto,
            TravelMode.CAR to R.id.rbCar,
            TravelMode.TRAIN to R.id.rbTrain,
            TravelMode.HSR to R.id.rbHsr,
            TravelMode.FLIGHT to R.id.rbFlight
        )
        rgMode.check(map[AppSettings.mode(this)] ?: R.id.rbAuto)
        rgMode.setOnCheckedChangeListener { _, id ->
            map.entries.firstOrNull { it.value == id }?.let {
                AppSettings.setMode(this, it.key)
                tvModeHint.text = it.key.hint
                Toast.makeText(this, "已切换为「${it.key.label}」，重新开始测速后生效", Toast.LENGTH_SHORT).show()
            }
        }
        tvModeHint.text = AppSettings.mode(this).hint

        tvLevelHint = findViewById(R.id.tvLevelHint)
        val rgLevel = findViewById<android.widget.RadioGroup>(R.id.rgLevel)
        val lvlMap = mapOf(
            LocLevel.HIGH to R.id.rbLvlHigh,
            LocLevel.STANDARD to R.id.rbLvlStd,
            LocLevel.POWER to R.id.rbLvlPower,
            LocLevel.CELL to R.id.rbLvlCell
        )
        rgLevel.check(lvlMap[AppSettings.level(this)] ?: R.id.rbLvlHigh)
        rgLevel.setOnCheckedChangeListener { _, id ->
            lvlMap.entries.firstOrNull { it.value == id }?.let {
                AppSettings.setLevel(this, it.key)
                tvLevelHint.text = it.key.hint
            }
        }
        tvLevelHint.text = AppSettings.level(this).hint

        val swCsv = findViewById<Switch>(R.id.swCsv)
        val swProbe = findViewById<Switch>(R.id.swProbe)
        val swMph = findViewById<Switch>(R.id.swMph)
        val etLimit = findViewById<EditText>(R.id.etLimit)
        val tvProbePath = findViewById<TextView>(R.id.tvProbePath)

        swCsv.isChecked = AppSettings.prefs(this).getBoolean("csv_enabled", true)
        swCsv.setOnCheckedChangeListener { _, on ->
            AppSettings.prefs(this).edit().putBoolean("csv_enabled", on).apply()
        }
        swProbe.isChecked = AppSettings.probeEnabled(this)
        swProbe.setOnCheckedChangeListener { _, on ->
            AppSettings.setProbe(this, on)
            Toast.makeText(this, if (on) "探针已开启，重新开始测速后写文件" else "探针已关闭", Toast.LENGTH_SHORT).show()
        }
        swMph.isChecked = AppSettings.mph(this)
        swMph.setOnCheckedChangeListener { _, on -> AppSettings.setMph(this, on) }

        val limit = AppSettings.prefs(this).getFloat("limit_kmh", 0f)
        etLimit.setText(if (limit > 0f) String.format(java.util.Locale.US, "%.0f", limit) else "")
        etLimit.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveLimit(etLimit)
        }

        val rgSim = findViewById<android.widget.RadioGroup>(R.id.rgSim)
        val simMap = mapOf(
            SimProfile.OFF to R.id.rbSimOff,
            SimProfile.HSR to R.id.rbSimHsr,
            SimProfile.TRAIN to R.id.rbSimTrain,
            SimProfile.FLIGHT to R.id.rbSimFlight,
            SimProfile.TUNNEL to R.id.rbSimTunnel
        )
        rgSim.check(simMap[AppSettings.sim(this)] ?: R.id.rbSimOff)
        rgSim.setOnCheckedChangeListener { _, id ->
            simMap.entries.firstOrNull { it.value == id }?.let { AppSettings.setSim(this, it.key) }
        }

        findViewById<View>(R.id.btnShareProbe).setOnClickListener { shareProbe() }

        tvProbePath.text = buildString {
            append("日志目录：").append(logsDir().absolutePath)
        }

        findViewById<TextView>(R.id.tvAbout).text = buildString {
            append("多普勒速度计 ")
            append(runCatching {
                packageManager.getPackageInfo(packageName, 0).versionName
            }.getOrDefault(""))
            append(" · 包名 ").append(packageName)
            append("\n探针 JSONL 每行一个定位点，含 hacc/speed/sigma/sats/cn0/mode，")
            append("拿到外部高铁/火车/飞机数据后可以直接做离线比对。")
        }
    }

    private fun saveLimit(et: EditText) {
        val v = (et.text.toString().toFloatOrNull() ?: 0f).coerceIn(0f, 2000f)
        AppSettings.prefs(this).edit().putFloat("limit_kmh", v).apply()
    }

    private fun logsDir(): File = getExternalFilesDir("logs") ?: filesDir

    private fun shareProbe() {
        val latest = logsDir().listFiles { f -> f.name.startsWith("probe_") && f.name.endsWith(".jsonl") }
            ?.maxByOrNull { it.lastModified() }
        if (latest == null) {
            Toast.makeText(this, "还没有探针文件，先开启探针并跑一段", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", latest)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "分享探针日志"))
        }.onFailure {
            Toast.makeText(this, "分享失败：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private lateinit var tvModeHint: TextView
    private lateinit var tvLevelHint: TextView
}
