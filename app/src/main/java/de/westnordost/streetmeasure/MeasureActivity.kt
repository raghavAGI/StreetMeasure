package de.westnordost.streetmeasure

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.PersistableBundle
import android.view.HapticFeedbackConstants.VIRTUAL_KEY
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.core.view.isGone
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState.TRACKING
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.sceneform.ArSceneView
import com.google.ar.sceneform.FrameTime
import com.google.ar.sceneform.Node
import com.google.ar.sceneform.Scene
import com.google.ar.sceneform.math.Quaternion
import com.google.ar.sceneform.math.Vector3
import com.google.ar.sceneform.rendering.Color
import com.google.ar.sceneform.rendering.MaterialFactory
import com.google.ar.sceneform.rendering.Renderable
import com.google.ar.sceneform.rendering.ShapeFactory
import de.westnordost.streetmeasure.databinding.ActivityMeasureBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tan

/** Activity to measure distances. Can be started as activity for result, which result in slightly
 * different UX, too.  */
class MeasureActivity : AppCompatActivity(), Scene.OnUpdateListener {

    private val createArCoreSession = ArCoreSessionCreator(this)
    private var initSessionOnResume = true

    private lateinit var binding: ActivityMeasureBinding
    private var arSceneView: ArSceneView? = null

    private val prefs get() = getPreferences(Context.MODE_PRIVATE)

    private var pointRenderable: Renderable? = null
    private var lineRenderable: Renderable? = null

    private var lineNode: Node? = null
    private var firstNode: Node? = null
    private var secondNode: Node? = null

    private var measureVertical: Boolean = false
    private var isFeetInch: Boolean = false
    private var isFlashOn: Boolean = false
    private var precisionCm: Int = 1
    private var precisionInch: Int = 1
    private var isDisplayUnitFixed: Boolean = false

    private var requestResult: Boolean = false
    private var measuringTapeColor: Int = -1

    private enum class MeasureState { READY, MEASURING, DONE }
    private var measureState: MeasureState = MeasureState.READY

    private var distance: Double = 0.0

    private val displayUnit: MeasureDisplayUnit get() =
        if (isFeetInch) MeasureDisplayUnitFeetInch(precisionInch)
        else MeasureDisplayUnitMeter(precisionCm)

    private val countriesWhereFeetInchIsUsed = setOf(
        "AG", "AS", "BS", "BZ", "DM", "FM", "GD", "GU", "KY", "LC", "LR", "MH", "MP",
        "PR", "PW", "US", "VC", "VG", "VI", "WS"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        val systemBarStyle = SystemBarStyle.dark(android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b))
        enableEdgeToEdge(systemBarStyle, systemBarStyle)
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        readIntent()
        distance = 0.0

        try {
            binding = ActivityMeasureBinding.inflate(layoutInflater)
        } catch (e: Exception) {
            finish()
            return
        }

        setContentView(binding.root)

        binding.directionButton.isGone = requestResult
        binding.unitButton.isGone = isDisplayUnitFixed
        binding.flashButton.isGone = true

        updateDirectionButtonEnablement()
        updateDirectionButtonImage()
        updateUnitButtonImage()
        updateFlashButtonImage()

        binding.startOverButton.setOnClickListener { clearMeasuring() }
        binding.acceptButton.setOnClickListener { returnMeasuringResult() }

        binding.directionButton.setOnClickListener { toggleDirection() }
        binding.unitButton.setOnClickListener { toggleUnit() }
        binding.flashButtonImage.setOnClickListener { toggleFlash() }

        binding.infoButton.setOnClickListener { InfoDialog(this).show() }

        if (savedInstanceState != null) {
            createArCoreSession.hasRequestedArCoreInstall = savedInstanceState.getBoolean(HAS_REQUESTED_AR_CORE_INSTALL)
        }
    }

    override fun onResume() {
        super.onResume()
        if (initSessionOnResume) {
            lifecycleScope.launch {
                initializeSession()
                initRenderables()
            }
        }
        if (arSceneView != null) {
            try {
                arSceneView?.resume()
                binding.handMotionView.isGone = false
                binding.trackingMessageTextView.isGone = true
            } catch (e: CameraNotAvailableException) {
                finish()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        arSceneView?.pause()
    }

    override fun onSaveInstanceState(outState: Bundle, outPersistentState: PersistableBundle) {
        super.onSaveInstanceState(outState, outPersistentState)
        outState.putBoolean(HAS_REQUESTED_AR_CORE_INSTALL, createArCoreSession.hasRequestedArCoreInstall)
    }

    override fun onDestroy() {
        super.onDestroy()
        arSceneView?.pause()
        arSceneView?.destroy()
        GlobalScope.launch(Dispatchers.Default) {
            arSceneView?.session?.close()
        }
    }

    private fun readIntent() {
        requestResult = intent.getBooleanExtra(PARAM_REQUEST_RESULT, false)
        measureVertical = intent.getBooleanExtra(PARAM_MEASURE_VERTICAL, measureVertical)

        val displayUnitStr = intent.getStringExtra(PARAM_UNIT)
        isFeetInch = when (displayUnitStr) {
            UNIT_METER -> false
            UNIT_FOOT_AND_INCH -> true
            else -> prefs.getBoolean(
                PREF_IS_FT_IN,
                resources.configuration.locales.get(0).country in countriesWhereFeetInchIsUsed
            )
        }
        isDisplayUnitFixed = when (displayUnitStr) {
            UNIT_METER, UNIT_FOOT_AND_INCH -> true
            else -> false
        }

        precisionCm = intent.getIntExtra(PARAM_PRECISION_CM, 1).coerceIn(1, 100)
        precisionInch = intent.getIntExtra(PARAM_PRECISION_INCH, 1).coerceIn(1, 12)

        val measuringTapeColorInt = intent.getIntExtra(PARAM_MEASURING_TAPE_COLOR, -1)
        measuringTapeColor = if (measuringTapeColorInt == -1) {
            android.graphics.Color.argb(255, 209, 64, 0)
        } else measuringTapeColorInt
    }

    private fun toggleDirection() {
        measureVertical = !measureVertical
        binding.directionButtonImage.animate()
            .rotation(if (measureVertical) 90f else 0f)
            .setDuration(150)
            .start()
    }

    private fun toggleUnit() {
        binding.unitButtonImage.flip(150) {
            isFeetInch = !isFeetInch
            prefs.edit {
                putBoolean(PREF_IS_FT_IN, isFeetInch)
            }
            updateMeasurementTextView()
            updateUnitButtonImage()
        }
        binding.measurementTextView.flip(150)
    }

    private fun toggleFlash() {
        isFlashOn = !isFlashOn
        enableFlashMode(isFlashOn)
        updateFlashButtonImage()
    }

    private fun updateDirectionButtonEnablement() {
        binding.directionButton.isEnabled = measureState != MeasureState.MEASURING
    }

    private fun updateDirectionButtonImage() {
        binding.directionButtonImage.rotation = if (measureVertical) 90f else 0f
    }

    private fun updateUnitButtonImage() {
        binding.unitButtonImage.setImageResource(when (displayUnit) {
            is MeasureDisplayUnitFeetInch -> R.drawable.ic_foot_24
            is MeasureDisplayUnitMeter ->    R.drawable.ic_meter_24
        })
    }

    private fun updateFlashButtonImage() {
        binding.flashButtonImage.setImageResource(
            if (isFlashOn) R.drawable.ic_flashlight_on_24
            else R.drawable.ic_flashlight_off_24
        )
    }

    override fun onUpdate(frameTime: FrameTime) {
        val frame = arSceneView?.arFrame ?: return

        binding.handMotionView.isGone = true

        setTrackingMessage(frame.camera.trackingFailureReason.messageResId)

        if (frame.camera.trackingState == TRACKING) {
            val hitResult = getHitResult(frame)
            binding.crosshair.isVisible = hitResult != null

            if (measureState == MeasureState.MEASURING) {
                if (measureVertical) {
                    updateVerticalMeasuring(frame.camera.displayOrientedPose)
                } else {
                    updateSecondPoint(hitResult)
                }
            }
        } else {
            binding.crosshair.isVisible = false
        }
    }

    private fun updateSecondPoint(hitResult: HitResult?) {
        if (hitResult != null) {
            secondNode?.worldPosition = hitResult.hitPose.position
            updateDistance()
        }
    }

    private fun setTrackingMessage(messageResId: Int?) {
        binding.trackingMessageTextView.isGone = messageResId == null
        messageResId?.let { binding.trackingMessageTextView.setText(messageResId) }
    }

    private suspend fun initializeSession() {
        initSessionOnResume = false
        val result = createArCoreSession()
        if (result is ArCoreSessionCreator.Success) {
            val session = result.session
            updateIsFlashAvailable(session)
            configureSession(session)
            addArSceneView(session)
        } else if (result is ArCoreSessionCreator.Failure) {
            val reason = result.reason
            if (reason == ArNotAvailableReason.AR_CORE_SDK_TOO_OLD) {
                Toast.makeText(this, R.string.ar_core_error_sdk_too_old, Toast.LENGTH_SHORT).show()
            } else if (reason == ArNotAvailableReason.NO_CAMERA_PERMISSION) {
                Toast.makeText(this, R.string.no_camera_permission_toast, Toast.LENGTH_SHORT).show()
            }
            finish()
        } else {
            initSessionOnResume = true
        }
    }

    private fun updateIsFlashAvailable(session: Session) {
        binding.flashButton.isGone = !isFlashAvailable(session.cameraConfig.cameraId)
    }

    private fun configureSession(session: Session) {
        val config = Config(session)
        config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        config.instantPlacementMode = Config.InstantPlacementMode.LOCAL_Y_UP
        if (session.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
            config.depthMode = Config.DepthMode.AUTOMATIC
        }
        config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
        config.cloudAnchorMode = Config.CloudAnchorMode.DISABLED
        config.lightEstimationMode = Config.LightEstimationMode.DISABLED
        config.flashMode = if (isFlashOn) Config.FlashMode.TORCH else Config.FlashMode.OFF
        session.configure(config)
    }

    private fun enableFlashMode(enable: Boolean) {
        val session = arSceneView?.session ?: return
        val config = session.config
        config.flashMode = if (enable) Config.FlashMode.TORCH else Config.FlashMode.OFF
        session.configure(config)
    }

    private fun isFlashAvailable(cameraId: String): Boolean = try {
        getSystemService<CameraManager>()
            ?.getCameraCharacteristics(cameraId)
            ?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
            ?: false
    } catch (e: Exception) { false }

    private fun addArSceneView(session: Session) {
        val arSceneView = ArSceneView(this)
        arSceneView.planeRenderer.isEnabled = false
        binding.arSceneViewContainer.addView(arSceneView, MATCH_PARENT, MATCH_PARENT)
        arSceneView.setupSession(session)
        arSceneView.scene.addOnUpdateListener(this)
        arSceneView.setOnClickListener { onTapPlane() }
        this.arSceneView = arSceneView
    }

    private fun onTapPlane() {
        when (measureState) {
            MeasureState.READY -> startMeasuring()
            MeasureState.MEASURING -> measuringDone()
            MeasureState.DONE -> if (!requestResult) clearMeasuring() else continueMeasuring()
        }
    }

    private suspend fun initRenderables() {
        val materialBlue = MaterialFactory.makeOpaqueWithColor(this, Color(measuringTapeColor)).await()
        // ** THE FIX: Center the cylinder at its origin (0,0,0) for perfect alignment **
        val cylinderCenter = Vector3.zero()
        pointRenderable = ShapeFactory.makeCylinder(0.03f, 0.005f, cylinderCenter, materialBlue)
        lineRenderable = ShapeFactory.makeCube(Vector3(0.02f, 0.005f, 1f), Vector3.zero(), materialBlue)
        listOfNotNull(pointRenderable, lineRenderable).forEach {
            it.isShadowCaster = false
            it.isShadowReceiver = false
        }
        firstNode?.renderable = pointRenderable
        secondNode?.renderable = pointRenderable
        lineNode?.renderable = lineRenderable
    }

    private fun getHitResult(frame: Frame): HitResult? {
        val centerX = binding.arSceneViewContainer.width / 2f
        val centerY = binding.arSceneViewContainer.height / 2f
        return frame.hitTest(centerX, centerY).firstOrNull()
    }

    private fun startMeasuring() {
        val frame = arSceneView?.arFrame ?: return
        val hitResult = getHitResult(frame) ?: return

        measureState = MeasureState.MEASURING
        updateDirectionButtonEnablement()
        binding.arSceneViewContainer.performHapticFeedback(VIRTUAL_KEY)

        firstNode = Node().apply {
            renderable = pointRenderable
            setParent(arSceneView!!.scene)
            worldPosition = hitResult.hitPose.position
        }

        secondNode = Node().apply {
            renderable = pointRenderable
            setParent(arSceneView!!.scene)
            worldPosition = hitResult.hitPose.position
        }
    }

    private fun measuringDone() {
        binding.arSceneViewContainer.performHapticFeedback(VIRTUAL_KEY)
        if (requestResult) binding.acceptResultContainer.isGone = false
        measureState = MeasureState.DONE
        updateDirectionButtonEnablement()
    }

    private fun continueMeasuring() {
        binding.arSceneViewContainer.performHapticFeedback(VIRTUAL_KEY)
        if (requestResult) binding.acceptResultContainer.isGone = true
        measureState = MeasureState.MEASURING
        updateDirectionButtonEnablement()
    }

    private fun clearMeasuring() {
        measureState = MeasureState.READY
        updateDirectionButtonEnablement()
        binding.arSceneViewContainer.performHapticFeedback(VIRTUAL_KEY)
        binding.measurementSpeechBubble.isInvisible = true
        binding.acceptResultContainer.isGone = true
        distance = 0.0
        firstNode?.setParent(null)
        firstNode = null
        secondNode?.setParent(null)
        secondNode = null
        lineNode?.setParent(null)
        lineNode = null
    }

    private fun returnMeasuringResult() {
        val resultIntent = Intent(RESULT_ACTION)
        when (val displayUnit = displayUnit) {
            is MeasureDisplayUnitFeetInch -> {
                val (feet, inches) = displayUnit.getRounded(distance)
                resultIntent.putExtra(RESULT_FEET, feet)
                resultIntent.putExtra(RESULT_INCHES, inches)
            }
            is MeasureDisplayUnitMeter -> {
                resultIntent.putExtra(RESULT_METERS, displayUnit.getRounded(distance))
            }
        }
        setResult(RESULT_OK, resultIntent)
        finish()
    }

    private fun updateVerticalMeasuring(cameraPose: Pose) {
        val cameraPos = cameraPose.position
        val nodePos = firstNode!!.worldPosition

        val cameraToNodeHeightDifference = cameraPos.y - nodePos.y
        val cameraToNodeDistanceOnPlane = sqrt((cameraPos.x - nodePos.x).pow(2) + (cameraPos.z - nodePos.z).pow(2))
        val cameraAngle = cameraPose.pitch

        val normalizedCameraAngle = normalizeRadians(cameraAngle.toDouble(), -PI)
        val pi2 = PI / 2
        if (normalizedCameraAngle < -pi2 * 2 / 3 || normalizedCameraAngle > +pi2 * 1 / 2) {
            setTrackingMessage(R.string.ar_core_tracking_error_too_steep_angle)
            return
        } else {
            setTrackingMessage(null)
        }

        val height = max(0f, cameraToNodeHeightDifference + cameraToNodeDistanceOnPlane * tan(cameraAngle))

        val pos = Vector3.add(nodePos, Vector3(0f, height, 0f))
        secondNode?.worldPosition = pos

        updateDistance()
    }

    private fun updateDistance() {
        val pos1 = firstNode?.worldPosition
        val pos2 = secondNode?.worldPosition
        val up = Vector3.up()
        val hasMeasurement = pos1 != null && pos2 != null

        binding.measurementSpeechBubble.isInvisible = !hasMeasurement
        if (!hasMeasurement) return

        val difference = Vector3.subtract(pos1, pos2)
        distance = difference.length().toDouble()
        updateMeasurementTextView()

        val line = getLineNode()
        line.worldPosition = Vector3.add(pos1, pos2).scaled(.5f)
        line.worldRotation = Quaternion.lookRotation(difference, up)
        line.localScale = Vector3(1f, 1f, distance.toFloat())
    }

    private fun updateMeasurementTextView() {
        binding.measurementTextView.text = displayUnit.format(distance)
    }

    private fun getLineNode(): Node {
        var node = lineNode
        if (node == null) {
            node = Node().apply {
                renderable = lineRenderable
                setParent(arSceneView!!.scene)
            }
            lineNode = node
        }
        return node
    }

    companion object {
        private const val HAS_REQUESTED_AR_CORE_INSTALL = "has_requested_ar_core_install"
        private const val PREF_IS_FT_IN = "pref_is_ft_in"
        const val PARAM_MEASURE_VERTICAL = "measure_vertical"
        const val PARAM_UNIT = "unit"
        const val UNIT_METER = "meter"
        const val UNIT_FOOT_AND_INCH = "foot_and_inch"
        const val PARAM_REQUEST_RESULT = "request_result"
        const val PARAM_PRECISION_CM = "precision_cm"
        const val PARAM_PRECISION_INCH = "precision_inch"
        const val PARAM_MEASURING_TAPE_COLOR = "measuring_tape_color"
        const val RESULT_ACTION = "de.westnordost.streetmeasure.RESULT_ACTION"
        const val RESULT_METERS = "meters"
        const val RESULT_FEET = "feet"
        const val RESULT_INCHES = "inches"
    }
}
