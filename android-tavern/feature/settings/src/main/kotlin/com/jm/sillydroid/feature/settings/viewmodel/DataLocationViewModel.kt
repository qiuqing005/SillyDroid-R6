package com.jm.sillydroid.feature.settings.viewmodel

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jm.sillydroid.domain.settings.DataArchiveRepository
import com.jm.sillydroid.domain.settings.TavernDataLocation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface LocationChange {
    data class Shared(val destination: String) : LocationChange
    data class Previous(val path: String, val shared: Boolean) : LocationChange
    data object Private : LocationChange
    data object Original : LocationChange
    data object RestoreAccess : LocationChange
}

internal sealed interface LocationStep {
    data object Idle : LocationStep
    data object Picking : LocationStep
    data object Resolving : LocationStep
    data class Confirm(val change: LocationChange) : LocationStep
    data class AwaitPermission(val change: LocationChange) : LocationStep
    data class Running(val progress: String? = null) : LocationStep
    data class Failed(val reason: String?) : LocationStep
    data class Completed(val change: LocationChange) : LocationStep
}

internal data class DataLocationState(
    val location: TavernDataLocation? = null,
    val step: LocationStep = LocationStep.Idle
) {
    val busy: Boolean get() = step != LocationStep.Idle && step !is LocationStep.Failed
}

/** Activity 重建时只重绘当前阶段。确认和授权仅在本次进程内有效，绝不从磁盘重放迁移。 */
internal class DataLocationViewModel(
    private val repository: DataArchiveRepository,
    private val io: CoroutineDispatcher
) : ViewModel() {
    private val current = MutableStateFlow(DataLocationState())
    val state = current.asStateFlow()
    private var refreshJob: Job? = null

    fun refresh() {
        if (current.value.busy) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            try {
                val location = withContext(io) { repository.dataLocation() }
                current.value = current.value.copy(location = location)
            } catch (e: Exception) {
                ensureActive()
                current.value = DataLocationState(step = LocationStep.Failed(e.message))
            }
        }
    }

    fun begin(change: LocationChange? = null) {
        if (current.value.busy) return
        refreshJob?.cancel()
        setStep(if (change == null) LocationStep.Picking else LocationStep.Confirm(change))
    }

    fun picked(uri: Uri?) {
        if (current.value.step != LocationStep.Picking) return
        if (uri == null) return cancel()
        setStep(LocationStep.Resolving)
        runOnIo {
            LocationStep.Confirm(LocationChange.Shared(repository.sharedDestination(uri)))
        }
    }

    fun cancel(reason: String? = null) {
        when (current.value.step) {
            is LocationStep.Confirm, is LocationStep.AwaitPermission, LocationStep.Picking ->
                setStep(if (reason == null) LocationStep.Idle else LocationStep.Failed(reason))
            else -> return
        }
    }

    /** 只有明确选择共享目录或修复共享访问时，才允许 UI 拉起权限窗口。 */
    fun confirm(hasPermission: Boolean): Boolean {
        val change = (current.value.step as? LocationStep.Confirm)?.change ?: return false
        val needsAccess = change is LocationChange.Shared || change == LocationChange.RestoreAccess ||
            (change is LocationChange.Previous && change.shared)
        if (!hasPermission && needsAccess) {
            setStep(LocationStep.AwaitPermission(change))
            return true
        }
        execute(change)
        return false
    }

    fun permissionGranted() {
        val step = current.value.step as? LocationStep.AwaitPermission ?: return
        execute(step.change)
    }

    private fun execute(change: LocationChange) {
        setStep(LocationStep.Running())
        runOnIo {
            when (change) {
                LocationChange.Original -> repository.restoreOriginalData()
                is LocationChange.Previous -> repository.undoDataReset(change.path)
                LocationChange.RestoreAccess -> {
                    val location = repository.dataLocation()
                    if (!location.shared || !location.available) return@runOnIo LocationStep.Failed(null)
                }
                is LocationChange.Shared, LocationChange.Private -> {
                    val destination = (change as? LocationChange.Shared)?.destination
                    repository.migrateUserData(destination) { message ->
                        // 仅发布最新进度；页面在主线程收集，不给每个文件排一个 UI 任务。
                        current.update { state ->
                            if (state.step is LocationStep.Running) state.copy(step = LocationStep.Running(message)) else state
                        }
                    }
                }
            }
            LocationStep.Completed(change)
        }
    }

    private fun runOnIo(block: suspend () -> LocationStep) {
        viewModelScope.launch {
            val next = try {
                withContext(io) { block() }
            } catch (e: Exception) {
                // 仓库内部超时也可能抛 CancellationException；只有页面任务本身取消才停止交付。
                ensureActive()
                LocationStep.Failed(e.message)
            }
            setStep(next)
            if (next is LocationStep.Failed) refresh()
        }
    }

    private fun setStep(step: LocationStep) {
        current.value = current.value.copy(step = step)
    }
}
