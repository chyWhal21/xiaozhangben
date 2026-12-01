package com.xiaozhangben.ledger.ui

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.databinding.FragmentAiSettingsBinding
import com.xiaozhangben.ledger.util.AiConfig
import com.xiaozhangben.ledger.util.AiConfigStore
import com.xiaozhangben.ledger.util.AiService
import com.xiaozhangben.ledger.util.SecureStore
import com.xiaozhangben.ledger.util.SecretResult

class AiSettingsFragment : Fragment() {

    private var _binding: FragmentAiSettingsBinding? = null
    private val binding get() = _binding!!
    private var suppressProviderChange = true

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAiSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.aiProviderSpinner.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_item,
            AiConfigStore.presets.map { it.name }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val config = AiConfigStore.load()
        val initial = AiConfigStore.presets.indexOfFirst { it.id == config.providerId }
            .coerceAtLeast(0)
        binding.aiProviderSpinner.setSelection(initial, false)
        binding.aiBaseUrlInput.setText(config.baseUrl)
        binding.aiModelInput.setText(config.model)
        binding.aiKeyInput.inputType =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        renderKeyState()

        binding.aiProviderSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    if (suppressProviderChange) return
                    applyPreset(position)
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            }
        suppressProviderChange = false

        binding.btnSaveAi.setOnClickListener { saveConfig() }
        binding.btnTestAi.setOnClickListener { testConnection() }
        binding.btnClearAiKey.setOnClickListener { confirmClearKey() }
    }

    private fun applyPreset(position: Int) {
        val preset = AiConfigStore.presets.getOrNull(position) ?: return
        binding.aiBaseUrlInput.setText(preset.baseUrl)
        binding.aiModelInput.setText(preset.model)
        if (preset.baseUrl.isBlank()) {
            binding.aiBaseUrlInput.requestFocus()
            toast("请按服务商控制台填写接口地址和模型名")
        }
    }

    private fun currentConfig(): AiConfig {
        val position = binding.aiProviderSpinner.selectedItemPosition.coerceAtLeast(0)
        val provider = AiConfigStore.presets[position]
        return AiConfig(
            providerId = provider.id,
            baseUrl = binding.aiBaseUrlInput.text?.toString()?.trim().orEmpty(),
            model = binding.aiModelInput.text?.toString()?.trim().orEmpty()
        )
    }

    private fun saveConfig() {
        val config = currentConfig()
        AiConfigStore.validate(config)?.let {
            toast(it)
            return
        }
        AiConfigStore.save(config)
        val newKey = binding.aiKeyInput.text?.toString()?.trim().orEmpty()
        var keySaveFailed = false
        if (newKey.isNotEmpty()) {
            keySaveFailed = !SecureStore.saveSecret(newKey)
            if (!keySaveFailed) binding.aiKeyInput.setText("")
        }
        renderKeyState()
        if (keySaveFailed) {
            toast("配置已保存，但 API Key 加密保存失败，请重试")
        } else {
            toast("AI 接口配置已保存")
        }
    }

    private fun testConnection() {
        val config = currentConfig()
        AiConfigStore.validate(config)?.let {
            toast(it)
            return
        }
        val entered = binding.aiKeyInput.text?.toString()?.trim().orEmpty()
        val key = if (entered.isNotEmpty()) {
            entered
        } else {
            when (val stored = SecureStore.loadSecret()) {
                is SecretResult.Success -> stored.value
                else -> {
                    showSecretState(stored)
                    return
                }
            }
        }
        binding.btnTestAi.isEnabled = false
        binding.btnTestAi.text = "测试中…"
        Thread {
            try {
                AiService.testConnection(config, key)
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    resetTestButton()
                    toast("连接成功")
                }
            } catch (e: Exception) {
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    resetTestButton()
                    toast("连接失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }.start()
    }

    private fun resetTestButton() {
        binding.btnTestAi.isEnabled = true
        binding.btnTestAi.text = "测试连接"
    }

    private fun confirmClearKey() {
        AlertDialog.Builder(requireContext())
            .setTitle("清除 API Key？")
            .setMessage("只删除本机保存的 Key 密文，接口地址、模型和账本数据不受影响。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ ->
                SecureStore.clearSecret()
                binding.aiKeyInput.setText("")
                renderKeyState()
                toast("API Key 已清除")
            }
            .show()
    }

    private fun renderKeyState() {
        val result = SecureStore.loadSecret()
        when (result) {
            is SecretResult.Success -> {
                binding.tvAiKeyState.text = "已配置：${SecureStore.mask(result.value)}"
                binding.tvAiKeyState.setTextColor(
                    ContextCompat.getColor(requireContext(), R.color.primary_dark)
                )
                binding.aiKeyInput.hint = "留空保留当前 Key；输入新 Key 可替换"
            }
            SecretResult.NotConfigured -> {
                binding.tvAiKeyState.text = "尚未配置 AI 接口"
                binding.tvAiKeyState.setTextColor(
                    ContextCompat.getColor(requireContext(), R.color.muted)
                )
                binding.aiKeyInput.hint = "输入 API Key"
            }
            SecretResult.KeyUnavailable -> {
                binding.tvAiKeyState.text = "API Key 已失效（重装或系统变更），请重新填写"
                binding.tvAiKeyState.setTextColor(
                    ContextCompat.getColor(requireContext(), R.color.warn)
                )
                binding.aiKeyInput.hint = "请输入新的 API Key"
            }
            SecretResult.DecryptionFailed -> {
                binding.tvAiKeyState.text = "API Key 数据异常，请重新填写"
                binding.tvAiKeyState.setTextColor(
                    ContextCompat.getColor(requireContext(), R.color.warn)
                )
                binding.aiKeyInput.hint = "请输入新的 API Key"
            }
        }
    }

    private fun showSecretState(result: SecretResult) {
        when (result) {
            SecretResult.NotConfigured -> toast("尚未配置 AI 接口")
            SecretResult.KeyUnavailable -> toast("API Key 已失效（重装或系统变更），请重新填写")
            SecretResult.DecryptionFailed -> toast("API Key 数据异常，请重新填写")
            is SecretResult.Success -> Unit
        }
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
