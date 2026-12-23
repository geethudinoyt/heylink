package dev.heylink.app

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.heylink.app.databinding.ActivitySettingsBinding
import dev.heylink.app.transfer.TransferPaths

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowHomeEnabled(true)
        binding.toolbar.setNavigationOnClickListener { finish() }

        val container = (application as HeyLinkApp).container
        val settings = container.settings

        binding.deviceNameInput.setText(settings.deviceName)
        binding.portInput.setText(settings.tcpPort.toString())
        binding.autostartSwitch.isChecked = settings.autostart
        binding.clipboardSwitch.isChecked = settings.clipboardSync
        binding.pairingSwitch.isChecked = settings.allowPairing
        binding.receiveFolderText.text = TransferPaths.receiveDir(this).absolutePath

        binding.saveButton.setOnClickListener {
            settings.deviceName = binding.deviceNameInput.text?.toString().orEmpty()
            settings.autostart = binding.autostartSwitch.isChecked
            settings.clipboardSync = binding.clipboardSwitch.isChecked
            settings.allowPairing = binding.pairingSwitch.isChecked
            binding.portInput.text?.toString()?.toIntOrNull()?.let { port ->
                if (port in 1..65535) settings.tcpPort = port
            }
            Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
