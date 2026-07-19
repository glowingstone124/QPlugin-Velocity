package org.qo.qPluginVelocity

import com.google.gson.JsonParser
import com.google.inject.Inject
import kotlinx.coroutines.delay
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextDecoration
import org.slf4j.Logger
import java.net.InetAddress
import kotlin.time.Duration.Companion.milliseconds

class JoinLeaveListener @Inject constructor(
	val logger: Logger,
) {

	suspend fun locIsCn(addr: InetAddress): Boolean {
		val ip = addr.hostAddress
		if (ip.startsWith("127.0.0.1")) return true
		var attempts = 0;
		while (attempts < 3) {
			try {
				val response = NetworkUtils.get("${Configuration.CONFIG.endpoint}/qo/download/ip?ip=$ip")
				return "true" == response
			} catch (e: Exception) {
				attempts++
				logger.info("[QPluginVelocity - IPQuery] IP query failed with following exception: $e")
				delay(400.milliseconds)
			}
		}
		return false
	}

	suspend fun validateRelationship(name: String): Pair<Boolean, Component> {
		val relationShip = try {
			JsonParser.parseString(
				NetworkUtils.get("${Configuration.CONFIG.endpoint}/qo/download/registry?name=$name")
			).asJsonObject
		} catch (e: Exception) {
			return false to Component.text("[500 Internal Server Error]内部验证出现错误。请等待之后再试。。。")
		}

		if (relationShip.get("affiliated")?.asBoolean == true) {
			val host = relationShip.get("host")
				?.takeUnless { it.isJsonNull }
				?.asString
				?.trim()

			if (host.isNullOrEmpty()) {
				logger.warn(
					"[QPluginVelocity - Registry] Affiliated account {} has no valid host: {}",
					name,
					relationShip
				)
				return false to Component.text("[500 Internal Server Error]附属账号信息不完整，请联系管理。")
			}

			logger.info(
				"[QPluginVelocity - Registry] Affiliated account {} accepted with host {}",
				name,
				host
			)
			return true to Component.text("[200 OK]附属账号已关联至：$host")
		}

		if (relationShip.has("code") && relationShip.get("code").asInt == 1) {
			return false to Component.text("[401 Unauthorized]您还没有注册QO账号，请前往app.qoriginal.vip注册您的账号并加入群946085440来验。")
				.append(Component.text("你的游戏名：$name").decorate(TextDecoration.BOLD))
		}

		if (relationShip.has("frozen") && relationShip.get("frozen").asBoolean) {
			return false to Component.text("[403 Forbidden]验证失败，原因：您的账户已经被冻结！")
				.append(Component.text("您的游戏名：$name").decorate(TextDecoration.BOLD))
				.append(Component.text(" 请私聊群主：1294915648了解更多"))
		}

		if (relationShip.has("score") && relationShip.get("score").asInt < 6) {
			return false to Component.text("[403 Forbidden]验证失败，原因：暂未通过文化水平核验。")
				.append(Component.text("您的游戏名：$name").decorate(TextDecoration.BOLD))
				.append(Component.text(" 请私聊群主：1294915648提交初中（含在读）及以上文化水平证明"))
		}
		return true to Component.text("[200 OK]")
	}
}
