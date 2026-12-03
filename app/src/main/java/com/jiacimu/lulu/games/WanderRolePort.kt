package com.jiacimu.lulu.games

import android.content.Context
import com.jiacimu.lulu.ai.CompanionContextMode
import com.jiacimu.lulu.ai.LuluAiServices
import com.jiacimu.lulu.ai.ModelUsage
import com.jiacimu.lulu.data.MigratedDomainStores
import java.util.function.Consumer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Uses the character's existing game model and context, not a new provider/configuration. */
class WanderRolePort(context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var busy = false

    fun request(data: JSONObject, respond: Consumer<JSONObject>) {
        val id = data.optInt("id")
        if (id <= 0) return
        fun answer(body: JSONObject) = respond.accept(body.put("id", id))
        fun error(message: String) = answer(JSONObject().put("error", message))
        val roster = MigratedDomainStores.characters.settings.value
        if (data.optString("type") == "roster") {
            answer(JSONObject().put("roles", JSONArray(roster.entries.take(80).map {
                JSONObject().put("id", it.key).put("name", it.value.displayName)
            })))
            return
        }
        if (data.optString("type") != "choose") return
        val role = data.optString("role")
        if (role !in roster) { error("找不到所选角色"); return }
        if (busy) { error("角色正在决定这一步"); return }
        val options = data.optJSONArray("options") ?: run { error("当前没有可用路线"); return }
        if (options.length() !in 1..7) { error("当前路线资料不完整");return }
        val ids = (0 until options.length()).mapNotNull { options.optJSONObject(it)?.optString("id") }
        if (ids.size != options.length() || ids.any { it !in ACTIONS }) { error("当前路线资料不完整");return }
        val facts = JSONObject().put("任务阶段",data.optInt("stage").coerceIn(0,2))
            .put("纪念册章节",data.optInt("chapter",-1).coerceIn(-1,4))
            .put("玩家位置", data.optJSONObject("player"))
            .put("本人位置", data.optJSONObject("companion"))
            .put("可选动作", options)
        busy = true
        scope.launch {
            try {
                val reply = withTimeout(20_000) {
                    LuluAiServices.gateway.generate(
                        characterId=role, facts=facts.toString(),
                        instruction="你和玩家正在《与你漫游》的真实街区。根据现场，从可选动作里选一个 actionId。阶段0要分开点亮两灯，阶段1要会合，阶段2可探索；纪念册章节2要在街尾分别站好拼合夹页，章节3在鸟居分开站好把夹页写入。不要说尚未执行的动作已经完成。只返回 JSON：{\"actionId\":\"合法id\",\"speech\":\"你自然会说的话，或空字符串\"}。",
                        source="游戏 · 与你漫游",title="与你漫游·选择下一步",usage=ModelUsage.Game,
                        contextMode=CompanionContextMode.Full,maxTokens=300,
                    ).getOrThrow()
                }
                val choice=GameActorChoiceCodec.parse(reply.text)
                if(choice==null || choice.actionId !in ids) error("角色没有选当前可用的动作")
                else if(role !in MigratedDomainStores.characters.settings.value) error("这位角色已不在通讯录里")
                else answer(JSONObject().put("actionId",choice.actionId).put("speech",choice.speech.take(130)))
            } catch(e: kotlinx.coroutines.TimeoutCancellationException) { error("角色这次没有及时回应，未执行动作") }
            catch(e: CancellationException) { throw e }
            catch(_: Exception) { error("游戏模型未能回应，请检查应用的游戏模型设置") }
            finally { busy=false }
        }
    }

    fun close() { scope.cancel() }

    private companion object {
        val ACTIONS=setOf("wait","follow","west","east","gate","street","end")
    }
}
