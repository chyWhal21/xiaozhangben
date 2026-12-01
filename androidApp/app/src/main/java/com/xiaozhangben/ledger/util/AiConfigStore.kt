package com.xiaozhangben.ledger.util

import com.xiaozhangben.ledger.data.Ledger

/** 只持久化非敏感的服务商配置；API Key 始终走 SecureStore。 */
object AiConfigStore {

    private const val PROVIDER_KEY = "ai_provider"
    private const val BASE_URL_KEY = "ai_base_url"
    private const val MODEL_KEY = "ai_model"

    val presets: List<AiProviderPreset> = AI_PROVIDER_PRESETS

    fun preset(id: String): AiProviderPreset? = aiProviderPreset(id)

    fun load(): AiConfig {
        val providerId = Ledger.getSetting(PROVIDER_KEY)
            ?.takeIf { preset(it) != null } ?: "openai"
        val fallback = preset(providerId) ?: presets.first()
        return AiConfig(
            providerId = providerId,
            baseUrl = Ledger.getSetting(BASE_URL_KEY) ?: fallback.baseUrl,
            model = Ledger.getSetting(MODEL_KEY) ?: fallback.model
        )
    }

    fun save(config: AiConfig) {
        Ledger.putSetting(PROVIDER_KEY, config.providerId)
        Ledger.putSetting(BASE_URL_KEY, config.baseUrl.trim())
        Ledger.putSetting(MODEL_KEY, config.model.trim())
    }

    fun validate(config: AiConfig): String? = validateAiConfig(config)
}
