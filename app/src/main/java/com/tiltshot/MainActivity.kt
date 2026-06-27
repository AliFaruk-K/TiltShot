package com.tiltshot

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tiltshot.databinding.ActivityMainBinding
import java.io.IOException
import java.io.OutputStream
import kotlin.math.atan2
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var sensorManager: SensorManager

    private var gyroscope: Sensor? = null
    private var accelerometer: Sensor? = null
    private var rotationVector: Sensor? = null

    private var selectedImageUri: Uri? = null
    private var currentTiltDegrees: Float = 0f

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    private var baselineAzimuth: Float? = null

    private var usesRotationVector = false

    private var integratedRoll = 0f
    private var lastGyroTimestamp: Long = 0L

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) openGallery() else showToast("Galeri izni gerekli")
        }

    private val galleryLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            uri?.let { loadImage(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        setupSensors()
        setupClickListeners()

        binding.btnSave.visibility = View.GONE
        binding.debugPanel.visibility = View.GONE
        binding.tvHint.visibility = View.VISIBLE
    }

    private fun setupSensors() {
        rotationVector = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        usesRotationVector = rotationVector != null
        binding.tvSensorType.text = if (usesRotationVector)
            "Sensör: Rotation Vector ✓" else "Sensör: Gyroscope (fallback)"
    }

    private fun registerSensors() {
        if (usesRotationVector) {
            sensorManager.registerListener(this, rotationVector, SensorManager.SENSOR_DELAY_UI)
        } else {
            gyroscope?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
            accelerometer?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        }
    }

    private fun unregisterSensors() = sensorManager.unregisterListener(this)

    override fun onResume() {
        super.onResume()
        if (selectedImageUri != null) registerSensors()
    }

    override fun onPause() {
        super.onPause()
        unregisterSensors()
    }

    private fun setupClickListeners() {
        binding.btnPickImage.setOnClickListener { checkPermissionAndOpenGallery() }

        binding.btnSave.setOnClickListener {
            selectedImageUri?.let { uri ->
                saveRotatedImage(uri, currentTiltDegrees)
            } ?: showToast("Önce bir fotoğraf seçin")
        }

        binding.btnResetBaseline.setOnClickListener {
            resetBaseline()
            showToast("Referans açı sıfırlandı")
        }
    }

    private fun checkPermissionAndOpenGallery() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.READ_MEDIA_IMAGES
        else
            Manifest.permission.READ_EXTERNAL_STORAGE

        when {
            ContextCompat.checkSelfPermission(this, permission) ==
                    PackageManager.PERMISSION_GRANTED -> openGallery()
            else -> requestPermissionLauncher.launch(permission)
        }
    }

    private fun openGallery() = galleryLauncher.launch("image/*")

    private fun loadImage(uri: Uri) {
        selectedImageUri = uri
        binding.imageView.setImageURI(uri)
        binding.tvHint.visibility = View.GONE
        binding.btnSave.visibility = View.VISIBLE
        binding.debugPanel.visibility = View.VISIBLE

        integratedRoll = 0f
        lastGyroTimestamp = 0L
        baselineAzimuth = null
        currentTiltDegrees = 0f
        updateDebugUI()

        registerSensors()
        showToast("Fotoğraf yüklendi — cihazı döndürün, sonra kaydet'e basın")
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> handleRotationVector(event)
            Sensor.TYPE_GYROSCOPE -> handleGyroscope(event)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun handleRotationVector(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)

        // Telefonu portre dik tutarken sağa/sola çevirme hareketi
        // (Z ekseni etrafında dönüş) = atan2(R[1], R[4])
        //   Dik portre          → ~0°
        //   Saat yönü 90°       → ~+90°
        //   Saat yönü ters 90°  → ~-90°
        //   Öne/arkaya yatırma  → neredeyse değişmez ✓
        val rollDeg = Math.toDegrees(
            Math.atan2(rotationMatrix[1].toDouble(), rotationMatrix[4].toDouble())
        ).toFloat()

        if (baselineAzimuth == null) {
            baselineAzimuth = rollDeg
        }

        var delta = rollDeg - baselineAzimuth!!

        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f

        currentTiltDegrees = delta
        updateDebugUI()
    }

    private fun handleGyroscope(event: SensorEvent) {
        if (lastGyroTimestamp != 0L) {
            val dt = (event.timestamp - lastGyroTimestamp) / 1_000_000_000f
            val deltaDeg = Math.toDegrees(-event.values[2].toDouble()).toFloat() * dt
            integratedRoll += deltaDeg
            currentTiltDegrees = integratedRoll
            updateDebugUI()
        }
        lastGyroTimestamp = event.timestamp
    }

    private fun updateDebugUI() {
        val rounded = (currentTiltDegrees * 10).roundToInt() / 10f
        binding.tvTiltAngle.text = "Eğim: ${rounded}°"
        binding.tvRotationInfo.text = buildString {
            append("Uygulanan rotasyon: ${-rounded}°\n")
            if (usesRotationVector) {
                val az = Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
                val pitch = Math.toDegrees(orientationAngles[1].toDouble()).toFloat()
                append("Azimuth: ${"%.1f".format(az)}°  Pitch: ${"%.1f".format(pitch)}°\n")
                append("Baseline: ${"%.1f".format(baselineAzimuth ?: 0f)}°")
            } else {
                append("(Gyro entegrasyon modu)")
            }
        }
    }

    private fun resetBaseline() {
        baselineAzimuth = null
        integratedRoll = 0f
        lastGyroTimestamp = 0L
        currentTiltDegrees = 0f
        updateDebugUI()
    }

    private fun saveRotatedImage(uri: Uri, tiltDegrees: Float) {
        try {
            val bitmap = decodeBitmapFromUri(uri) ?: run {
                showToast("Fotoğraf okunamadı"); return
            }

            val rotated = rotateBitmap(bitmap, tiltDegrees)
            bitmap.recycle()
            saveBitmapToGallery(rotated)
            rotated.recycle()

        } catch (e: Exception) {
            showToast("Kayıt hatası: ${e.localizedMessage}")
        }
    }

    private fun decodeBitmapFromUri(uri: Uri): Bitmap? {
        return try {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } catch (e: IOException) {
            null
        }
    }

    private fun rotateBitmap(source: Bitmap, degrees: Float): Bitmap {
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun saveBitmapToGallery(bitmap: Bitmap) {
        val filename = "TiltShot_${System.currentTimeMillis()}.jpg"
        val outputStream: OutputStream?

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/TiltShot")
            }
            val imageUri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            outputStream = imageUri?.let { contentResolver.openOutputStream(it) }
        } else {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                .resolve("TiltShot").also { it.mkdirs() }
            outputStream = dir.resolve(filename).outputStream()
        }

        outputStream?.use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            showToast("✓ Kaydedildi: $filename")
        } ?: showToast("Dosya oluşturulamadı")
    }

    private fun showToast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}