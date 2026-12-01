package com.github.digitallyrefined.androidipcamera.activities

import android.app.Activity
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SeekBarPreference
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.R
import com.github.digitallyrefined.androidipcamera.StreamingService
import com.github.digitallyrefined.androidipcamera.helpers.InputValidator
import com.github.digitallyrefined.androidipcamera.helpers.ListenInterface
import com.github.digitallyrefined.androidipcamera.helpers.RecordingsHelper
import com.github.digitallyrefined.androidipcamera.helpers.RtspServer
import com.github.digitallyrefined.androidipcamera.helpers.SecureStorage
import com.github.digitallyrefined.androidipcamera.helpers.TlsHelper
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelConfig
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelController
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportFragmentManager
            .beginTransaction()
            .replace(android.R.id.content, SettingsFragment())
            .commit()

        // AppCompat extends the action bar behind the status bar on Android 15+, but
        // leaves the content edge to edge and dispatches the window insets to it.
        // Consume them so the preference list starts below the action bar and above
        // the navigation bar.
        val content = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                systemBars.left,
                systemBars.top,
                systemBars.right,
                systemBars.bottom
            )
            insets
        }
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private var openTunnelPollJob: Job? = null

        private val pickCertificateFile = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                handleCertificateResult(result.data)
            }
        }

        private val pickRecordingFolder = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                handleRecordingFolderResult(result.data)
            }
        }

        companion object {
            private const val PREF_ONVIF_NAME = "onvif_name"
            private const val PREF_ONVIF_PORT = "onvif_port"
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)

            // Starting the camera/microphone foreground service from BOOT_COMPLETED is only
            // blocked on Android 14+, where the app posts a notification instead. Only warn while
            // the option is enabled.
            findPreference<androidx.preference.CheckBoxPreference>("start_on_boot")?.apply {
                summaryProvider = Preference.SummaryProvider<androidx.preference.CheckBoxPreference> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && it.isChecked) {
                        "⚠️ Atenção: o Android 14+ não permite iniciar a câmera ou o microfone automaticamente após a inicialização. Uma notificação será exibida para abrir o aplicativo e iniciar a transmissão."
                    } else {
                        "Início automático no Android 13 ou anterior. No Android 14+ uma notificação será exibida"
                    }
                }
            }

            // Set up certificate selection preference
            findPreference<Preference>("certificate_path")?.apply {
                setOnPreferenceClickListener {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-pkcs12", "application/pkcs12", "*/*"))
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    pickCertificateFile.launch(
                        Intent.createChooser(intent, "Selecionar certificado TLS")
                    )
                    true
                }

                setOnPreferenceChangeListener { _, _ ->
                    // Restart server when certificate path changes
                    restartStreamingServer()
                    true
                }
            }

            val secureStorage = SecureStorage(requireContext())

            // Configure authentication enable/disable checkbox
            findPreference<androidx.preference.CheckBoxPreference>("enable_auth")?.apply {
                // Initialize visibility based on current value
                val enabled = isChecked
                findPreference<EditTextPreference>("username")?.isVisible = enabled
                findPreference<EditTextPreference>("password")?.isVisible = enabled

                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    // Show/hide username and password preferences
                    findPreference<EditTextPreference>("username")?.isVisible = enabled
                    findPreference<EditTextPreference>("password")?.isVisible = enabled
                    // Restart server when authentication setting changes
                    restartStreamingServer()
                    true
                }
            }

            // Configure TLS checkbox and version to hide/show certificate options
            val tlsCheckbox = findPreference<androidx.preference.CheckBoxPreference>("tls_enabled")
            fun updateTlsVisibility(enabled: Boolean) {
                findPreference<androidx.preference.ListPreference>("tls_version")?.isVisible = enabled
                findPreference<Preference>("certificate_path")?.isVisible = enabled
                findPreference<EditTextPreference>("certificate_password")?.isVisible = enabled
                findPreference<Preference>("test_certificate")?.isVisible = enabled
            }
            updateTlsVisibility(tlsCheckbox?.isChecked ?: true)
            tlsCheckbox?.setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as Boolean
                updateTlsVisibility(enabled)
                restartStreamingServer()
                true
            }
            findPreference<androidx.preference.ListPreference>("tls_version")?.setOnPreferenceChangeListener { _, _ ->
                restartStreamingServer()
                true
            }

            // Configure username (optional - defaults available)
            findPreference<EditTextPreference>("username")?.apply {
                // Load current value from secure storage
                val currentUsername =
                    secureStorage.getSecureString(SecureStorage.KEY_USERNAME, "") ?: ""
                text = currentUsername
                summary = if (currentUsername.isBlank()) "Não definido" else currentUsername

                setOnPreferenceChangeListener { _, newValue ->
                    val username = newValue.toString()
                    if (username.isNotEmpty() && !InputValidator.isValidUsername(username)) {
                        Toast.makeText(requireContext(),
                            "O usuário deve ter de 1 a 50 caracteres e usar apenas letras, números, hífens ou sublinhados",
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    // Store securely (empty string means use default)
                    secureStorage.putSecureString(SecureStorage.KEY_USERNAME, username)
                    summary = if (username.isBlank()) "Não definido" else username
                    // Restart server when username changes
                    restartStreamingServer()
                    true
                }
            }

            // Configure password (optional - defaults available)
            findPreference<EditTextPreference>("password")?.apply {
                // Never reveal the stored password, only whether one is set.
                summary = if (
                    (secureStorage.getSecureString(SecureStorage.KEY_PASSWORD, "") ?: "").isEmpty()
                ) {
                    "Não definido"
                } else {
                    "***"
                }

                // Do not show the existing password when editing
                setOnBindEditTextListener { editText ->
                    editText.text = null
                    editText.hint = "Digite uma nova senha"
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val password = newValue.toString()

                    // Empty input means "no change" – keep existing password
                    if (password.isEmpty()) {
                        return@setOnPreferenceChangeListener false
                    }

                    if (!InputValidator.isValidPassword(password)) {
                        Toast.makeText(
                            requireContext(),
                            "A senha deve ter de 8 a 128 caracteres, com letras maiúsculas, minúsculas e número",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }

                    // Store securely only; do not persist plaintext in SharedPreferences
                    secureStorage.putSecureString(SecureStorage.KEY_PASSWORD, password)
                    summary = "***"
                    // Restart server when password changes
                    restartStreamingServer()
                    // Returning false prevents EditTextPreference from saving the plaintext
                    false
                }
            }

            findPreference<androidx.preference.CheckBoxPreference>("camera_mirror")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    sendImageSetting("mirror", newValue as Boolean)
                    true
                }
            }

            setupCameraSelectionPreference()
            setupCameraZoomPreference()

            findPreference<androidx.preference.ListPreference>("camera_rotation")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val angle = newValue.toString().toIntOrNull()
                        ?.takeIf { it in listOf(0, 90, 180, 270) }
                        ?: return@setOnPreferenceChangeListener false
                    sendImageSetting("rotate", angle)
                    true
                }
            }

            findPreference<androidx.preference.ListPreference>("stream_denoise")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val level = newValue.toString().toIntOrNull()
                        ?.takeIf { it in 0..100 }
                        ?: return@setOnPreferenceChangeListener false
                    sendImageSetting("denoise", level)
                    true
                }
            }

            // Configure main video/transmission preferences. These keys are already consumed
            // by StreamingService, so the settings screen only exposes the existing pipeline.
            findPreference<androidx.preference.ListPreference>("stream_res")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val value = newValue.toString()
                    if (value != "auto" && value !in listOf("640x480", "1280x720", "1920x1080")) {
                        return@setOnPreferenceChangeListener false
                    }
                    restartCameraForVideoSettings()
                    true
                }
            }

            findPreference<androidx.preference.ListPreference>("stream_fps")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val fps = newValue.toString().toIntOrNull()
                    if (fps !in listOf(24, 30, 60)) {
                        return@setOnPreferenceChangeListener false
                    }
                    restartCameraForVideoSettings()
                    true
                }
            }

            findPreference<androidx.preference.ListPreference>("stream_bitrate")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val value = newValue.toString().lowercase()
                    if (value != "auto" && value.toIntOrNull() !in listOf(1000, 2000, 4000, 6000, 8000)) {
                        return@setOnPreferenceChangeListener false
                    }
                    restartCameraForVideoSettings()
                    true
                }
            }

            findPreference<androidx.preference.ListPreference>("stream_bitrate_mode")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    if (newValue.toString() !in listOf("vbr", "cbr")) {
                        return@setOnPreferenceChangeListener false
                    }
                    restartCameraForVideoSettings()
                    true
                }
            }

            findPreference<androidx.preference.ListPreference>("stream_keyframe_interval")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    val seconds = newValue.toString().toIntOrNull()
                    if (seconds !in 1..120) {
                        return@setOnPreferenceChangeListener false
                    }
                    restartCameraForVideoSettings()
                    true
                }
            }

            // Configure streaming port preference
            findPreference<EditTextPreference>("server_port")?.apply {
                setOnBindEditTextListener { editText ->
                    editText.inputType = android.text.InputType.TYPE_CLASS_NUMBER
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val portStr = newValue.toString()
                    val port = portStr.toIntOrNull()
                    if (port == null || port !in 1..65535) {
                        Toast.makeText(
                            requireContext(),
                            "A porta deve estar entre 1 e 65535",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (isRtspEnabled() && port == configuredRtspPort()) {
                        Toast.makeText(requireContext(), "A porta já está sendo usada pelo servidor RTSP", Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (isRtspEnabled() && port == configuredOnvifPort()) {
                        Toast.makeText(requireContext(), "A porta já está sendo usada pelo servidor ONVIF", Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = "Porta $port"
                    restartStreamingServer()
                    true
                }
            }

            // Interface shared by the web, RTSP and ONVIF servers. The list is rebuilt from the
            // interfaces present when settings are opened, so it never offers a stale address.
            findPreference<androidx.preference.ListPreference>(ListenInterface.PREF)?.apply {
                val options = ListenInterface.options()
                entries = options.map { it.first }.toTypedArray()
                entryValues = options.map { it.second }.toTypedArray()
                // Migrates IP addresses saved by older versions to the matching interface name.
                value = ListenInterface.value(requireContext())
                summaryProvider = Preference.SummaryProvider<androidx.preference.ListPreference> {
                    it.entry ?: "Todas as interfaces"
                }
                setOnPreferenceChangeListener { _, newValue ->
                    if (newValue.toString() !in entryValues) {
                        return@setOnPreferenceChangeListener false
                    }
                    restartStreamingServer()
                    true
                }
            }

            // Optional RTSP/ONVIF server: shares the camera, encoder and credentials with the HTTP
            // server. ONVIF is part of this switch.
            findPreference<androidx.preference.CheckBoxPreference>(RtspServer.PREF_ENABLED)?.apply {
                setRtspOptionsVisible(isChecked)
                setOnvifOptionsVisible(isChecked)
                summaryProvider = Preference.SummaryProvider<androidx.preference.CheckBoxPreference> {
                    "Disponibiliza a câmera em ${if (TlsHelper.isEnabled(requireContext())) "rtsps" else "rtsp"}://[ip_address]:[port]/live (vídeo H.264, áudio AAC) e ativa a descoberta/controle ONVIF para VLC, Frigate, NVRs e Home Assistant, usando o mesmo usuário e senha"
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    if (enabled && configuredRtspPort() == configuredHttpPort()) {
                        Toast.makeText(requireContext(),
                            "A porta RTSP deve ser diferente da porta de transmissão",
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (enabled && configuredRtspPort() == configuredOnvifPort()) {
                        Toast.makeText(requireContext(),
                            "A porta RTSP deve ser diferente da porta ONVIF",
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (enabled && configuredOnvifPort() == configuredHttpPort()) {
                        Toast.makeText(requireContext(),
                            "A porta ONVIF deve ser diferente da porta de transmissão",
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    setRtspOptionsVisible(enabled)
                    setOnvifOptionsVisible(enabled)
                    restartStreamingServer()
                    true
                }
            }

            findPreference<EditTextPreference>(RtspServer.PREF_PORT)?.apply {
                setOnBindEditTextListener { editText ->
                    editText.inputType = android.text.InputType.TYPE_CLASS_NUMBER
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val port = newValue.toString().toIntOrNull()
                    if (port == null || port !in 1..65535) {
                        Toast.makeText(requireContext(), "A porta deve estar entre 1 e 65535", Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (port == configuredHttpPort()) {
                        Toast.makeText(requireContext(), "A porta RTSP deve ser diferente da porta de transmissão", Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (isRtspEnabled() && port == configuredOnvifPort()) {
                        Toast.makeText(requireContext(), "A porta RTSP deve ser diferente da porta ONVIF", Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = "Porta $port"
                    restartStreamingServer()
                    true
                }
            }

            // ONVIF follows the RTSP switch: it advertises the RTSP stream and motion events.
            findPreference<EditTextPreference>(PREF_ONVIF_NAME)?.apply {
                setOnPreferenceChangeListener { _, _ ->
                    restartStreamingServer()
                    true
                }
            }

            findPreference<EditTextPreference>(PREF_ONVIF_PORT)?.apply {
                setOnBindEditTextListener { editText ->
                    editText.inputType = android.text.InputType.TYPE_CLASS_NUMBER
                }
                setOnPreferenceChangeListener { _, newValue ->
                    val port = newValue.toString().toIntOrNull()
                    if (port == null || port !in 1..65535) {
                        Toast.makeText(requireContext(), "A porta deve estar entre 1 e 65535", Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (port == configuredHttpPort()) {
                        Toast.makeText(requireContext(), "A porta ONVIF deve ser diferente da porta de transmissão", Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (port == configuredRtspPort()) {
                        Toast.makeText(requireContext(), "A porta ONVIF deve ser diferente da porta RTSP", Toast.LENGTH_LONG).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = "Porta $port"
                    restartStreamingServer()
                    true
                }
            }

            // Add validation for certificate password
            findPreference<EditTextPreference>("certificate_password")?.apply {
                // Do not pre-fill the existing certificate password when editing
                setOnBindEditTextListener { editText ->
                    editText.text = null
                    editText.hint = "Digite a senha do certificado"
                }

                setOnPreferenceChangeListener { _, newValue ->
                    val password = newValue.toString()
                    if (!InputValidator.isValidCertificatePassword(password)) {
                        Toast.makeText(
                            requireContext(),
                            "A senha do certificado é muito longa (máximo de 256 caracteres)",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }

                    // Basic validation - check if password is not empty for certificate usage
                    if (password.isEmpty()) {
                        Toast.makeText(
                            requireContext(),
                            "A senha do certificado é obrigatória",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }

                    // Store securely only; do not persist plaintext in SharedPreferences
                    secureStorage.putSecureString(SecureStorage.KEY_CERT_PASSWORD, password)
                    Toast.makeText(
                        requireContext(),
                        "Senha do certificado salva. Use 'Testar configuração do certificado' para validar",
                        Toast.LENGTH_SHORT
                    ).show()
                    // Restart server when certificate password changes
                    restartStreamingServer()
                    // Returning false prevents EditTextPreference from saving the plaintext
                    false
                }
            }

            // Configure the video recording storage location (defaults to Movies/AndroidIPCamera)
            findPreference<Preference>("recording_storage_uri")?.apply {
                summary = recordingStorageSummary()
                setOnPreferenceClickListener {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        )
                    }
                    pickRecordingFolder.launch(
                        Intent.createChooser(intent, "Selecionar pasta de gravação")
                    )
                    true
                }
            }

            findPreference<Preference>("reset_recording_storage")?.apply {
                setOnPreferenceClickListener {
                    val current = RecordingsHelper.customStorageUri(requireContext())
                    if (current != null) {
                        try {
                            requireContext().contentResolver.releasePersistableUriPermission(
                                current,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            )
                        } catch (_: Exception) {
                            // Permission may already be gone; nothing to release
                        }
                    }
                    PreferenceManager.getDefaultSharedPreferences(requireContext()).edit {
                        remove(RecordingsHelper.PREF_RECORDING_STORAGE_URI)
                    }
                    findPreference<Preference>("recording_storage_uri")?.summary = recordingStorageSummary()
                    Toast.makeText(requireContext(),
                        "As gravações serão salvas em ${RecordingsHelper.DEFAULT_RELATIVE_PATH}",
                        Toast.LENGTH_SHORT).show()
                    true
                }
            }

            // Add test certificate functionality
            findPreference<Preference>("test_certificate")?.apply {
                setOnPreferenceClickListener {
                    val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
                    val certificatePath = prefs.getString("certificate_path", null)
                    val certPassword = secureStorage.getSecureString(SecureStorage.KEY_CERT_PASSWORD, "")

                    if (certPassword.isNullOrEmpty()) {
                        Toast.makeText(requireContext(),
                            "A senha do certificado não foi configurada. Defina-a acima primeiro",
                            Toast.LENGTH_LONG).show()
                        return@setOnPreferenceClickListener true
                    }

                    val isValid = if (certificatePath != null) {
                        // Test the private copy that the servers actually load.
                        val privateFile = File(requireContext().filesDir, "certificate.p12")
                        if (privateFile.exists()) {
                            InputValidator.validateCertificateFile(privateFile, certPassword)
                        } else {
                            val certUri = certificatePath.toUri()
                            InputValidator.validateCertificateUsability(requireContext(), certUri, certPassword)
                        }
                    } else {
                        // Test built-in certificate
                        InputValidator.validateBuiltInCertificate(requireContext(), certPassword)
                    }

                    if (isValid) {
                        Toast.makeText(requireContext(),
                            "✅ A configuração do certificado é válida",
                            Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(requireContext(),
                            "❌ Falha na validação do certificado. Verifique a senha e o arquivo do certificado",
                            Toast.LENGTH_LONG).show()
                    }

                    true
                }
            }

            setupOpenTunnelPreferences()

            // Hiding the sponsor button is the app's way of thanking donors.
            findPreference<androidx.preference.CheckBoxPreference>("hide_sponsor")?.apply {
                setOnPreferenceChangeListener { _, newValue ->
                    if (newValue == true) {
                        Toast.makeText(
                            requireContext(),
                            "Obrigado pela sua doação!",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    true
                }
            }
        }

        override fun onResume() {
            super.onResume()
            startOpenTunnelPolling()
        }

        override fun onPause() {
            openTunnelPollJob?.cancel()
            openTunnelPollJob = null
            super.onPause()
        }

        private fun setupOpenTunnelPreferences() {
            findPreference<androidx.preference.CheckBoxPreference>(OpenTunnelConfig.PREF_ENABLED)?.apply {
                setOpenTunnelOptionsVisible(isChecked)
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    setOpenTunnelOptionsVisible(enabled)
                    if (!enabled) {
                        val status = OpenTunnelController.status(requireContext())
                        val wasRegistrared = status.registered || status.connected
                        // Drop a live tunnel but keep the identity and every other preference.
                        requireContext().startService(
                            Intent(requireContext(), StreamingService::class.java).setAction(
                                StreamingService.ACTION_OPEN_TUNNEL_DISCONNECT
                            )
                        )
                        if (wasRegistrared) {
                            Toast.makeText(
                                requireContext(),
                                "OpenTunnel desconectado",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    true
                }
            }

            findPreference<ReadOnlyEditTextPreference>(OpenTunnelConfig.PREF_API_URL)?.apply {
                summary = OpenTunnelConfig.apiUrl(requireContext())
                positiveButtonText = "Salvar"
                negativeButtonText = "Cancelarar"
                // EditTextPreference ignores android:inputType from the XML, so ask the keyboard
                // for its URL layout here: text class plus the URI variation.
                setOnBindEditTextListener { editText ->
                    editText.inputType =
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
                onReadOnlyClick = {
                    Toast.makeText(requireContext(), registeredServerMessage(), Toast.LENGTH_LONG).show()
                }
                setOnPreferenceChangeListener { _, newValue ->
                    val raw = newValue?.toString().orEmpty().trim()
                    val normalized = OpenTunnelConfig.normalizeApiUrl(raw)
                    val status = OpenTunnelController.status(requireContext())
                    if ((status.registered || status.hasFiles) &&
                        normalized != OpenTunnelConfig.apiUrl(requireContext())) {
                        Toast.makeText(
                            requireContext(),
                            registeredServerMessage(),
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    if (raw.isEmpty()) {
                        // An empty field means "use the default", not an invalid URL.
                        text = OpenTunnelConfig.DEFAULT_API_URL
                        summary = OpenTunnelConfig.DEFAULT_API_URL
                        return@setOnPreferenceChangeListener false
                    }
                    if (normalized == null) {
                        Toast.makeText(
                            requireContext(),
                            "Digite uma URL de servidor http(s), como https://opentunnel.xyz",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceChangeListener false
                    }
                    summary = normalized
                    true
                }
            }

            findPreference<Preference>("opentunnel_status")?.apply {
                isSelectable = false
                setOnPreferenceClickListener {
                    val url = OpenTunnelController.status(requireContext()).url
                    if (url.isNullOrBlank()) return@setOnPreferenceClickListener false
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, url)
                    }
                    startActivity(Intent.createChooser(send, "Compartilhar URL do túnel"))
                    true
                }
            }

            findPreference<Preference>("opentunnel_action")?.apply {
                setOnPreferenceClickListener {
                    val problem = OpenTunnelConfig.credentialsProblem(requireContext())
                    if (problem != null) {
                        Toast.makeText(requireContext(), problem, Toast.LENGTH_LONG).show()
                        return@setOnPreferenceClickListener true
                    }
                    if (!OpenTunnelController.isAvailable) {
                        Toast.makeText(
                            requireContext(),
                            OpenTunnelController.unavailableReason ?: "O OpenTunnel não está disponível nesta versão",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setOnPreferenceClickListener true
                    }
                    val registered = OpenTunnelController.status(requireContext()).registered
                    val action = if (registered) {
                        StreamingService.ACTION_OPEN_TUNNEL_CONNECT
                    } else {
                        StreamingService.ACTION_OPEN_TUNNEL_REGISTER
                    }
                    requireContext().startService(
                        Intent(requireContext(), StreamingService::class.java).setAction(action)
                    )
                    Toast.makeText(
                        requireContext(),
                        if (registered) "Conectando o OpenTunnel…" else "Registrando o OpenTunnel…",
                        Toast.LENGTH_SHORT
                    ).show()
                    true
                }
            }

            findPreference<Preference>("opentunnel_disconnect")?.apply {
                setOnPreferenceClickListener {
                    AlertDialog.Builder(requireContext())
                        .setTitle("Desconectar e desassociar?")
                        .setMessage(
                            "Depois que o túnel for removido, sua URL pública não poderá ser recuperada."
                        )
                        .setPositiveButton("Desconectar e desassociar") { _, _ ->
                            requireContext().startService(
                                Intent(requireContext(), StreamingService::class.java).setAction(
                                    StreamingService.ACTION_OPEN_TUNNEL_FORGET
                                )
                            )
                            Toast.makeText(
                                requireContext(),
                                "Desconectando e excluindo os arquivos do OpenTunnel…",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        .setNegativeButton("Cancelar", null)
                        .show()
                    true
                }
            }

            refreshOpenTunnelPreferences()
        }

        private fun registeredServerMessage(): String =
            "Use Desconectar e desassociar antes de trocar de servidor."

        private fun setOpenTunnelOptionsVisible(visible: Boolean) {
            listOf(
                OpenTunnelConfig.PREF_API_URL,
                "opentunnel_status",
                "opentunnel_action",
                "opentunnel_disconnect"
            ).forEach { findPreference<Preference>(it)?.isVisible = visible }
        }

        private fun startOpenTunnelPolling() {
            openTunnelPollJob?.cancel()
            openTunnelPollJob = lifecycleScope.launch {
                while (isActive) {
                    refreshOpenTunnelPreferences()
                    delay(1_000)
                }
            }
        }

        private fun refreshOpenTunnelPreferences() {
            val context = context ?: return
            val enabled = OpenTunnelConfig.isEnabled(context)
            setOpenTunnelOptionsVisible(enabled)
            if (!enabled) return

            val status = OpenTunnelController.status(context)
            val registered = status.registered
            val connected = status.connected
            val unavailable = !OpenTunnelController.isAvailable

            findPreference<ReadOnlyEditTextPreference>(OpenTunnelConfig.PREF_API_URL)?.apply {
                summary = OpenTunnelConfig.apiUrl(context)
                readOnly = registered || status.hasFiles
            }

            findPreference<Preference>("opentunnel_status")?.apply {
                summary = when {
                    unavailable -> OpenTunnelController.unavailableReason ?: "Indisponível"
                    status.busy -> status.progressText()
                    connected -> status.url ?: status.hostname ?: "Conectado"
                    status.state == OpenTunnelStatus.STATE_STOPPED -> status.progressText()
                    !registered && status.hasFiles -> "Registro incompleto · não conectado"
                    !registered -> "Não registrado"
                    else -> "Registrado · não conectado"
                }
                // A live public URL can be shared; every other state is informational only.
                isSelectable = connected && !status.url.isNullOrBlank()
            }

            findPreference<Preference>("opentunnel_action")?.apply {
                // Progress lives in the status row, so only offer the action when it can run.
                isVisible = !connected && !status.busy
                isEnabled = !unavailable
                if (registered) {
                    title = "Conectar"
                    summary = "Conectar o túnel registrado desta câmera"
                } else {
                    title = "Registrar"
                    summary = "Criar um túnel público e conectar"
                }
            }

            findPreference<Preference>("opentunnel_disconnect")?.apply {
                // Registrared identities can be removed whether connected or not. Incomplete
                // provisioning (e.g. a failed certificate request) can be cleared too.
                isVisible = registered || status.hasFiles
                isEnabled = !unavailable && status.state != OpenTunnelStatus.STATE_FORGETTING
            }
        }

        private fun handleCertificateResult(data: Intent?) {
            if (data != null) {
                data.data?.let { uri ->
                    val certificatePath = uri.toString()

                    // Enhanced certificate validation
                    if (!InputValidator.isValidCertificatePath(requireContext(), certificatePath)) {
                        Toast.makeText(requireContext(),
                            "Arquivo de certificado inválido. Deve ser um arquivo .p12 ou .pfx válido com menos de 10 MB",
                            Toast.LENGTH_LONG).show()
                        return@let
                    }

                    // Validate certificate can actually be loaded and used
                    val secureStorage = SecureStorage(requireContext())
                    val certPassword = secureStorage.getSecureString(SecureStorage.KEY_CERT_PASSWORD, "")
                    val certificateUri = certificatePath.toUri()

                    // Keep a private copy so the certificate does not depend on URI permissions
                    // that may be lost when the app restarts.
                    val privateFile = File(requireContext().filesDir, "certificate.p12")
                    try {
                        requireContext().contentResolver.openInputStream(certificateUri)?.use { input ->
                            privateFile.outputStream().use { output -> input.copyTo(output) }
                        } ?: throw IllegalStateException("Não foi possível abrir o arquivo selecionado")
                    } catch (e: Exception) {
                        Toast.makeText(
                            requireContext(),
                            "Não foi possível armazenar o certificado: ${e.message}",
                            Toast.LENGTH_LONG
                        ).show()
                        return@let
                    }

                    // Ask for persistable access when the provider supports it. The private copy
                    // above is what the servers actually use, so failure here is not fatal.
                    if (uri.scheme == "content") {
                        try {
                            requireContext().contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        } catch (_: Exception) {
                            // Provider does not offer persistable grants; the private copy covers it.
                        }
                    }

                    // Store the certificate path
                    preferenceManager.sharedPreferences?.edit {
                        putString("certificate_path", certificatePath)
                    }
                    // Update the preference summary
                    findPreference<Preference>("certificate_path")?.summary = certificatePath

                    // A certificate generated on first launch has a random password that the user
                    // never sees. If the stored password does not unlock the new file, clear it so
                    // the user is prompted to enter the password for this certificate. Selection
                    // must not fail just because the password has not been set yet.
                    val unlocked = !certPassword.isNullOrEmpty() &&
                        InputValidator.validateCertificateFile(privateFile, certPassword)
                    if (!unlocked && !certPassword.isNullOrEmpty()) {
                        secureStorage.removeSecureString(SecureStorage.KEY_CERT_PASSWORD)
                    }

                    if (unlocked) {
                        Toast.makeText(
                            requireContext(),
                            "Certificado configurado. Reinicie o aplicativo para aplicar as alterações",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            requireContext(),
                            "Certificado selecionado. Defina a senha em Senha do certificado e depois use Testar configuração do certificado.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        private fun handleRecordingFolderResult(data: Intent?) {
            if (data != null) {
                data.data?.let { uri ->
                    try {
                        requireContext().contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                        PreferenceManager.getDefaultSharedPreferences(requireContext()).edit {
                            putString(RecordingsHelper.PREF_RECORDING_STORAGE_URI, uri.toString())
                        }
                        findPreference<Preference>("recording_storage_uri")?.summary = recordingStorageSummary()
                        Toast.makeText(requireContext(),
                            "Local das gravações atualizado", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Toast.makeText(requireContext(),
                            "Não foi possível usar essa pasta: ${e.message}",
                            Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        /** Summary for the storage preference: the chosen folder name or the default path. */
        private fun recordingStorageSummary(): String {
            val uri = RecordingsHelper.customStorageUri(requireContext())
                ?: return "Padrão: ${RecordingsHelper.DEFAULT_RELATIVE_PATH}"
            val name = DocumentFile.fromTreeUri(requireContext(), uri)?.name
            return "Pasta personalizada: ${name ?: uri}"
        }

        private fun setRtspOptionsVisible(visible: Boolean) {
            listOf(RtspServer.PREF_PORT)
                .forEach { findPreference<Preference>(it)?.isVisible = visible }
        }

        private fun setOnvifOptionsVisible(visible: Boolean) {
            listOf(PREF_ONVIF_NAME, PREF_ONVIF_PORT)
                .forEach { findPreference<Preference>(it)?.isVisible = visible }
        }

        private fun configuredHttpPort(): Int =
            preferenceManager.sharedPreferences?.getString("server_port", null)?.toIntOrNull() ?: 4444

        private fun configuredRtspPort(): Int =
            preferenceManager.sharedPreferences?.getString(RtspServer.PREF_PORT, null)?.toIntOrNull()
                ?: RtspServer.DEFAULT_PORT

        private fun configuredOnvifPort(): Int =
            preferenceManager.sharedPreferences?.getString(PREF_ONVIF_PORT, null)?.toIntOrNull() ?: 8000

        private fun isRtspEnabled(): Boolean =
            preferenceManager.sharedPreferences?.getBoolean(RtspServer.PREF_ENABLED, false) == true

        private fun setupCameraSelectionPreference() {
            val preference = findPreference<androidx.preference.ListPreference>("camera_selection")
                ?: return

            val cameraManager = requireContext().getSystemService(CameraManager::class.java)
            val entries = mutableListOf<String>()
            val values = mutableListOf<String>()

            try {
                val backIds = mutableListOf<String>()
                val frontIds = mutableListOf<String>()
                val externalIds = mutableListOf<String>()

                for (id in cameraManager.cameraIdList) {
                    val characteristics = cameraManager.getCameraCharacteristics(id)
                    when (characteristics.get(CameraCharacteristics.LENS_FACING)) {
                        CameraCharacteristics.LENS_FACING_BACK -> backIds += id
                        CameraCharacteristics.LENS_FACING_FRONT -> frontIds += id
                        CameraCharacteristics.LENS_FACING_EXTERNAL -> externalIds += id
                    }
                }

                fun addGroup(ids: List<String>, label: String) {
                    ids.forEachIndexed { index, id ->
                        val suffix = if (ids.size == 1) "" else " " + (index + 1)
                        entries += label + suffix
                        values += id
                    }
                }

                addGroup(backIds, "Traseira")
                addGroup(frontIds, "Frontal")
                addGroup(externalIds, "Externa")

                if (values.isEmpty()) return

                preference.entries = entries.toTypedArray()
                preference.entryValues = values.toTypedArray()

                val prefs = preferenceManager.sharedPreferences
                val saved = prefs?.getString("camera_id", null)
                preference.value = if (saved in values) saved else values.firstOrNull()
                preference.summaryProvider =
                    Preference.SummaryProvider<androidx.preference.ListPreference> {
                        it.entry ?: "Câmera padrão"
                    }

                preference.setOnPreferenceChangeListener { _, newValue ->
                    val cameraId = newValue.toString()
                    if (cameraId !in values) return@setOnPreferenceChangeListener false

                    preferenceManager.sharedPreferences?.edit {
                        putString("camera_id", cameraId)
                    }
                    setupCameraZoomPreference()
                    requireContext().startService(
                        Intent(requireContext(), StreamingService::class.java).apply {
                            action = StreamingService.ACTION_SELECT_CAMERA
                            putExtra(StreamingService.EXTRA_CAMERA_ID, cameraId)
                        }
                    )
                    true
                }
            } catch (_: Exception) {
                preference.isEnabled = false
                preference.summary = "Não foi possível listar as câmeras disponíveis"
            }
        }

        private fun setupCameraZoomPreference() {
            val preference = findPreference<SeekBarPreference>("camera_zoom")
                ?: return

            preference.min = 10
            preference.max = 100
            preference.isIconSpaceReserved = false

            fun cameraMaxZoom(): Int {
                return try {
                    val cameraManager = requireContext().getSystemService(CameraManager::class.java)
                    val cameraId = preferenceManager.sharedPreferences?.getString("camera_id", null)
                    val id = cameraId ?: cameraManager.cameraIdList.firstOrNull() ?: return 10
                    val characteristics = cameraManager.getCameraCharacteristics(id)
                    val maxZoom = characteristics.get(
                        CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM
                    ) ?: 1f
                    (maxZoom * 10f).toInt().coerceIn(10, 100)
                } catch (_: Exception) {
                    100
                }
            }

            fun updateSummary(value: Int) {
                preference.summary = String.format(java.util.Locale.US, "Zoom: %.1fx", value / 10f)
            }

            preference.max = cameraMaxZoom()

            val prefs = preferenceManager.sharedPreferences
            val cameraId = prefs?.getString("camera_id", null)
            val storedZoom = cameraId?.let { id ->
                prefs.getString("zoom_$id", null)?.toFloatOrNull()
            } ?: 1f
            preference.value = (storedZoom * 10f).toInt().coerceIn(preference.min, preference.max)
            updateSummary(preference.value)

            preference.setOnPreferenceChangeListener { _, newValue ->
                val value = (newValue as? Int)?.coerceIn(preference.min, preference.max)
                    ?: return@setOnPreferenceChangeListener false
                sendImageSetting("zoom", value)
                updateSummary(value)
                true
            }
        }

        private fun sendImageSetting(type: String, value: Any) {
            val intent = Intent(requireContext(), StreamingService::class.java).apply {
                action = StreamingService.ACTION_UPDATE_IMAGE_SETTINGS
                putExtra(StreamingService.EXTRA_IMAGE_SETTING, type)
                when (value) {
                    is Boolean -> putExtra(StreamingService.EXTRA_IMAGE_BOOL, value)
                    is Int -> putExtra(StreamingService.EXTRA_IMAGE_INT, value)
                }
            }
            requireContext().startService(intent)
        }

        private fun restartCameraForVideoSettings() {
            requireContext().startService(
                Intent(requireContext(), StreamingService::class.java).apply {
                    action = StreamingService.ACTION_RESTART_CAMERA
                }
            )
            Toast.makeText(requireContext(), "Vídeo reiniciando...", Toast.LENGTH_SHORT).show()
        }

        private fun restartStreamingServer() {
            val intent = Intent(requireContext(), StreamingService::class.java).apply {
                action = StreamingService.ACTION_RESTART_SERVER
            }
            requireContext().startService(intent)
            Toast.makeText(requireContext(), "Servidor reiniciando...", Toast.LENGTH_SHORT).show()
        }
    }
}
