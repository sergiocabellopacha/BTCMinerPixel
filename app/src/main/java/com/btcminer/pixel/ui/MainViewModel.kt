package com.btcminer.pixel.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.btcminer.pixel.data.MinerSettings
import com.btcminer.pixel.data.MinerStats
import com.btcminer.pixel.data.SettingsRepository
import com.btcminer.pixel.data.StatsRepository
import com.btcminer.pixel.service.MiningService
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = SettingsRepository(app)

    /** null hasta que DataStore entrega el primer valor. */
    val settings: StateFlow<MinerSettings?> =
        repo.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val stats: StateFlow<MinerStats> = StatsRepository.stats

    fun update(transform: (MinerSettings) -> MinerSettings) {
        viewModelScope.launch { repo.update(transform) }
    }

    /** Solo se llama desde un gesto del usuario con la app en primer plano. */
    fun startMining() {
        StatsRepository.update { it.copy(errorMessage = null) }
        getApplication<Application>().startForegroundService(MiningService.startIntent(getApplication()))
    }

    fun stopMining() {
        getApplication<Application>().startService(MiningService.stopIntent(getApplication()))
    }
}
