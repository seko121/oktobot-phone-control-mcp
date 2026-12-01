package io.github.seko121.oktobot.backend

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import io.github.seko121.oktobot.core.ScreenAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Shared protocol mapping; the transport chooses pipes or a bound Binder. */
abstract class CommandBackend(protected val context: Context) : VirtualScreenBackend {
    protected abstract suspend fun transact(request: JSONObject): JSONObject
    protected abstract suspend fun connect(config: VirtualScreenConfig): JSONObject
    /** Start the privileged engine without creating a virtual display (main-display mode). */
    protected abstract suspend fun connectMain(): JSONObject
    protected abstract suspend fun disconnect()
    /** App-side cleanup for a closed virtual display that keeps the transport alive for main mode. */
    protected open fun closeVirtualDisplayOnly() {}
    @Volatile protected var active: VirtualScreenHandle? = null
    @Volatile protected var mainActive: Boolean = false
    @Volatile protected var observation: ScreenObservation? = null

    /** Keep the transport alive while main-display mode uses it. */
    protected suspend fun disconnectUnlessMain() { if (!mainActive) disconnect() }

    override suspend fun ensureMainEngine(): BackendResult = try {
        if (!mainActive) {
            connectMain().checked()
            mainActive = true
        }
        BackendResult.success("main_display" to true)
    } catch (c: CancellationException) { throw c } catch (failure: Exception) { failure.asBackendFailure() }

    override suspend fun releaseMainEngine() {
        if (!mainActive) return
        mainActive = false
        if (active == null) disconnect()
    }

    override suspend fun create(config: VirtualScreenConfig): Result<VirtualScreenHandle> = try {
        result {
            check(active == null) { "DISPLAY_ALREADY_ACTIVE" }
            val response = connect(config).checked()
            VirtualScreenHandle(response.getString("handleId"), response.getInt("displayId"), config).also { check(it.displayId > 0); active = it }
        }.onFailure { withContext(NonCancellable) { disconnectUnlessMain() } }
    } catch(cancelled: CancellationException) {
        // Cancellation can occur after the privileged process created its display
        // but before the caller received a handle. It still owns cleanup here.
        withContext(NonCancellable) { disconnectUnlessMain() }
        throw cancelled
    }

    override suspend fun close(handle: VirtualScreenHandle): BackendResult {
        try { if (active?.id == handle.id) transact(packet(handle, "close")) }
        finally { active = null; observation = null; if (mainActive) closeVirtualDisplayOnly() else disconnect() }
        return BackendResult.success("closed" to true)
    }

    override suspend fun checkAlive(handle: VirtualScreenHandle): Boolean = try {
        transact(packet(handle, "probe")).checked(); true
    } catch(c: CancellationException) { throw c } catch(_: Exception) { false }

    override suspend fun launch(handle: VirtualScreenHandle, component: String, uri: String?, restartApproved: Boolean): BackendResult = response {
        transact(packet(handle, "launch").put("component", component).put("uri", uri.orEmpty())
            .put("restartApproved", restartApproved).put("ownerPackage", context.packageName))
    }

    override suspend fun observe(handle: VirtualScreenHandle): Result<ScreenObservation> = result {
        val data = transact(packet(handle, "observe")).checked()
        val bytes = Base64.decode(data.getString("image"), Base64.DEFAULT)
        ScreenObservation(UUID.randomUUID().toString(), handle.id, 0, data.getInt("width"), data.getInt("height"), data.getInt("rotation"),
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("DISPLAY_FRAME_UNAVAILABLE"),
            frameFingerprint = data.optString("fingerprint"),deviceInteractive = if(data.has("interactive")) data.getBoolean("interactive") else null).also { observation = it }
    }

    override suspend fun inspect(handle: VirtualScreenHandle): Result<ScreenObservation> = result {
        val data = transact(packet(handle, "validate")).checked()
        ScreenObservation(UUID.randomUUID().toString(), handle.id, 0, data.getInt("width"), data.getInt("height"), data.getInt("rotation"),
            deviceInteractive = data.getBoolean("interactive")).also { observation = it }
    }

    override suspend fun observeMain(): Result<ScreenObservation> = result {
        val data = transact(mainPacket("observe")).checked()
        val bytes = Base64.decode(data.getString("image"), Base64.DEFAULT)
        ScreenObservation(UUID.randomUUID().toString(), "main-display", 0, data.getInt("width"), data.getInt("height"), data.getInt("rotation"),
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("DISPLAY_FRAME_UNAVAILABLE"),
            frameFingerprint = data.optString("fingerprint"), deviceInteractive = if(data.has("interactive")) data.getBoolean("interactive") else null).also { observation = it }
    }

    override suspend fun inspectMain(): Result<ScreenObservation> = result {
        val data = transact(mainPacket("validate")).checked()
        ScreenObservation(UUID.randomUUID().toString(), "main-display", 0, data.getInt("width"), data.getInt("height"), data.getInt("rotation"),
            deviceInteractive = data.getBoolean("interactive")).also { observation = it }
    }

    override suspend fun nodesMain(observationId: String): Result<NodeSnapshot> = result {
        val service = ScreenAccessibilityService.current ?: error("ACCESSIBILITY_NOT_ENABLED")
        service.snapshot(0, observationId)
    }

    override suspend fun operateMain(operation: BackendOperation): BackendResult {
        if (operation is BackendOperation.NodeAction || operation is BackendOperation.Text) {
            val validation = mainPacket("validate")
            observation?.let { validation.put("expectedWidth", it.width).put("expectedHeight", it.height).put("expectedRotation", it.rotation) }
            transact(validation).checked()
        }
        if (operation is BackendOperation.NodeAction) {
            val service = ScreenAccessibilityService.current ?: return BackendResult.failure("ACCESSIBILITY_NODES_UNAVAILABLE")
            return service.act(0, operation)
        }
        if (operation is BackendOperation.Text) {
            ScreenAccessibilityService.current?.setFocusedText(0, operation.value, operation.replace)?.let { if (it.ok || it.code != "FOCUSED_EDITOR_UNAVAILABLE") return it }
        }
        return response {
            val p = when (operation) {
                is BackendOperation.Tap -> mainPacket("tap").put("x", operation.x).put("y", operation.y)
                is BackendOperation.LongPress -> mainPacket("long_press").put("x", operation.x).put("y", operation.y).put("durationMs", operation.durationMs)
                is BackendOperation.Swipe -> mainPacket("swipe").put("points", JSONArray(operation.points.map { listOf(it.first, it.second) })).put("durationMs", operation.durationMs)
                is BackendOperation.Scroll -> mainPacket("scroll").put("x", operation.x).put("y", operation.y).put("delta", operation.delta)
                is BackendOperation.Key -> mainPacket("key").put("keyCode", operation.keyCode)
                BackendOperation.Back -> mainPacket("key").put("keyCode", 4)
                is BackendOperation.Text -> mainPacket("text").put("value", operation.value).put("replace", operation.replace)
                is BackendOperation.NodeAction -> error("UNREACHABLE")
            }
            observation?.let { p.put("expectedWidth", it.width).put("expectedHeight", it.height).put("expectedRotation", it.rotation) }
            transact(p)
        }
    }

    override suspend fun launchMain(component: String, uri: String?, restartApproved: Boolean): BackendResult = response {
        transact(mainPacket("launch").put("component", component).put("uri", uri.orEmpty())
            .put("restartApproved", restartApproved).put("ownerPackage", context.packageName))
    }

    override suspend fun startRecord(handle: VirtualScreenHandle): BackendResult = response {
        transact(packet(handle, "start_record"))
    }

    override suspend fun stopRecord(handle: VirtualScreenHandle): BackendResult = response {
        transact(packet(handle, "stop_record"))
    }

    override suspend fun startRecordMain(): BackendResult = response {
        transact(mainPacket("start_record"))
    }

    override suspend fun stopRecordMain(): BackendResult = response {
        transact(mainPacket("stop_record"))
    }

    override suspend fun switchApp(handle: VirtualScreenHandle, packageName: String?): BackendResult = response {
        transact(packet(handle, "switch_app").put("package", packageName.orEmpty()))
    }

    override suspend fun switchAppMain(packageName: String?): BackendResult = response {
        transact(mainPacket("switch_app").put("package", packageName.orEmpty()))
    }

    override suspend fun checkMainAlive(): Boolean = try {
        transact(mainPacket("probe")).checked(); true
    } catch(c: CancellationException) { throw c } catch(_: Exception) { false }

    protected fun mainPacket(action: String): JSONObject = JSONObject().put("action", action).put("target", "main")

    override suspend fun showPreview(handle: VirtualScreenHandle): BackendResult = response { transact(packet(handle, "preview")) }

    override suspend fun nodes(handle: VirtualScreenHandle, observationId: String): Result<NodeSnapshot> = result {
        check(active?.id == handle.id) { "STALE_VIRTUAL_SCREEN" }
        val service = ScreenAccessibilityService.current ?: error("ACCESSIBILITY_NOT_ENABLED")
        service.snapshot(handle.displayId, observationId)
    }

    override suspend fun operate(handle: VirtualScreenHandle, operation: BackendOperation): BackendResult {
        if (operation is BackendOperation.NodeAction || operation is BackendOperation.Text) {
            val validation = packet(handle,"validate")
            observation?.let { validation.put("expectedWidth",it.width).put("expectedHeight",it.height).put("expectedRotation",it.rotation) }
            transact(validation).checked()
        }
        if (operation is BackendOperation.NodeAction) {
            val service = ScreenAccessibilityService.current ?: return BackendResult.failure("ACCESSIBILITY_NODES_UNAVAILABLE")
            return service.act(handle.displayId, operation)
        }
        if (operation is BackendOperation.Text) {
            ScreenAccessibilityService.current?.setFocusedText(handle.displayId, operation.value, operation.replace)?.let { if (it.ok || it.code != "FOCUSED_EDITOR_UNAVAILABLE") return it }
        }
        return response {
            val p = when (operation) {
                is BackendOperation.Tap -> packet(handle, "tap").put("x", operation.x).put("y", operation.y)
                is BackendOperation.LongPress -> packet(handle, "long_press").put("x", operation.x).put("y", operation.y).put("durationMs", operation.durationMs)
                is BackendOperation.Swipe -> packet(handle, "swipe").put("points", JSONArray(operation.points.map { listOf(it.first, it.second) })).put("durationMs", operation.durationMs)
                is BackendOperation.Scroll -> packet(handle, "scroll").put("x", operation.x).put("y", operation.y).put("delta", operation.delta)
                is BackendOperation.Key -> packet(handle, "key").put("keyCode", operation.keyCode)
                BackendOperation.Back -> packet(handle, "key").put("keyCode", 4)
                is BackendOperation.Text -> packet(handle, "text").put("value", operation.value).put("replace", operation.replace)
                is BackendOperation.NodeAction -> error("UNREACHABLE")
            }
            observation?.let { p.put("expectedWidth", it.width).put("expectedHeight", it.height).put("expectedRotation", it.rotation) }
            transact(p)
        }
    }

    protected fun configPacket(config: VirtualScreenConfig) = JSONObject().put("action", "create")
        .put("width", config.width).put("height", config.height).put("density", config.density)
        .put("rotation", config.rotation).put("allowScreenOff", config.allowScreenOff).put("idleTimeoutMinutes", config.idleTimeoutMinutes)
    protected fun packet(handle: VirtualScreenHandle, action: String): JSONObject {
        check(active?.id == handle.id) { "STALE_VIRTUAL_SCREEN" }
        return JSONObject().put("action", action).put("handleId", handle.id)
    }
    protected fun JSONObject.checked(): JSONObject { if (!optBoolean("ok")) throw BackendException(optString("code", "BACKEND_OPERATION_FAILED"), optString("detail", optString("code", "BACKEND_OPERATION_FAILED"))); return this }
    private suspend fun response(block: suspend () -> JSONObject): BackendResult = try {
        val json = block()
        BackendResult(json.optBoolean("ok"), json.optString("code").takeIf { it.isNotBlank() }, values = json.keys().asSequence().associateWith { json.opt(it) }.filterKeys { it != "image" })
    } catch (c: CancellationException) { throw c } catch (failure: Exception) { failure.asBackendFailure() }
    private suspend fun <T> result(block: suspend () -> T): Result<T> = try { Result.success(block()) } catch (c: CancellationException) { throw c } catch (failure: Exception) { Result.failure(failure) }
}
