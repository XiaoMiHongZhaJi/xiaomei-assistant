package com.xiaomei.assistant

import com.google.common.truth.Truth.assertThat
import com.xiaomei.assistant.homeassistant.HaClient
import com.xiaomei.assistant.homeassistant.HaEntity
import com.xiaomei.assistant.model.CustomCommandRule
import com.xiaomei.assistant.model.LlmConfig
import org.junit.Test

class HaClientTest {
  @Test
  fun `normalize base url adds scheme and trims trailing slash`() {
    assertThat(HaClient.normalizeBaseUrl("192.168.10.225:8123")).isEqualTo("http://192.168.10.225:8123")
    assertThat(HaClient.normalizeBaseUrl(" http://192.168.10.225:8123/ ")).isEqualTo("http://192.168.10.225:8123")
    assertThat(HaClient.normalizeBaseUrl("https://ha.example.com/")).isEqualTo("https://ha.example.com")
    assertThat(HaClient.normalizeBaseUrl("   ")).isEmpty()
  }

  @Test
  fun `configured requires both url and token`() {
    assertThat(HaClient.isConfigured(LlmConfig())).isFalse()
    assertThat(HaClient.isConfigured(LlmConfig(homeAssistantBaseUrl = "192.168.1.2:8123"))).isFalse()
    assertThat(HaClient.isConfigured(LlmConfig(homeAssistantToken = "token"))).isFalse()
    assertThat(
      HaClient.isConfigured(
        LlmConfig(homeAssistantBaseUrl = "192.168.1.2:8123", homeAssistantToken = "token")
      )
    ).isTrue()
  }

  @Test
  fun `display state keeps unit for temperature`() {
    val entity = entity(state = "26", unit = "°C")

    assertThat(entity.displayState).isEqualTo("26°C")
  }

  @Test
  fun `display state separates unit for non temperature`() {
    val entity = entity(state = "80", unit = "%")

    assertThat(entity.displayState).isEqualTo("80 %")
  }

  @Test
  fun `render reply uses default template when blank`() {
    val rule = CustomCommandRule(id = "1", name = "温度", pattern = "当前温度", type = "home_assistant")

    assertThat(HaClient.renderReadReply(rule, entity(state = "26", unit = "°C"), "当前温度多少"))
      .isEqualTo("客厅温度 26°C")
  }

  @Test
  fun `render reply expands template placeholders`() {
    val rule = CustomCommandRule(
      id = "1",
      name = "温度",
      pattern = "当前温度",
      type = "home_assistant",
      haReplyTemplate = "现在{name}是{state}{unit}"
    )

    assertThat(HaClient.renderReadReply(rule, entity(state = "26", unit = "°C"), "当前温度多少"))
      .isEqualTo("现在客厅温度是26°C")
  }

  @Test
  fun `render reply expands attribute placeholders`() {
    val rule = CustomCommandRule(
      id = "1",
      name = "湿度",
      pattern = "湿度",
      type = "home_assistant",
      haReplyTemplate = "{name} {battery} 电量，值 {state}{unit}"
    )
    val entity = entity(state = "45", unit = "%").copy(attributes = mapOf("battery" to "88"))

    assertThat(HaClient.renderReadReply(rule, entity, "湿度多少"))
      .isEqualTo("客厅温度 88 电量，值 45%")
  }

  private fun entity(state: String, unit: String) = HaEntity(
    entityId = "sensor.living_room_temperature",
    state = state,
    friendlyName = "客厅温度",
    unit = unit,
    attributes = mapOf("unit_of_measurement" to unit)
  )
}
