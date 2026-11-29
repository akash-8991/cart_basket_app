package com.smartcart.server.ops

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.smartcart.server.chat.allowAi
import com.smartcart.server.chat.newChat
import com.smartcart.server.chat.say
import com.smartcart.server.support.loginBody
import com.smartcart.server.support.postJson
import com.smartcart.server.support.register
import com.smartcart.server.support.withApp
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 5.5: the alert rules (`ops/prometheus/alerts.yml`) and dashboard (`ops/grafana/smartcart-overview.json`)
 * describe what the server really exports. A renamed metric, audit action or outcome fails here instead of
 * silently never firing. Every alert has a severity, a summary and a runbook section that exists.
 */
class MonitoringRulesTest {
    private val root = File(System.getProperty("contractsDir")).parentFile
    private val rules: List<JsonNode> = ObjectMapper(YAMLFactory()).readTree(File(root, "ops/prometheus/alerts.yml"))["groups"].flatMap { it["rules"].toList() }
    private val dashboard: JsonNode = ObjectMapper().readTree(File(root, "ops/grafana/smartcart-overview.json"))
    private val exprs = rules.map { it["alert"].asText() to it["expr"].asText() } +
        dashboard["panels"].flatMap { p -> p["targets"]?.map { "panel ${p["title"].asText()}" to it["expr"].asText() }.orEmpty() }

    private val main = File(root, "backend/src/main/kotlin").walk().filter { it.extension == "kt" }.joinToString("\n") { it.readText() }

    /** Audit actions the code records; "data.${r.kind}_completed" stands for both kinds. */
    private val auditActions = Regex("""audit\.record\("([a-z_.${'$'}{}]+)"""").findAll(main).map { it.groupValues[1] }
        .flatMap { if ("\${r.kind}" in it) listOf("export", "delete").map { k -> it.replace("\${r.kind}", k) } else listOf(it) }.toSet()
    private val aiOutcomes = Regex("""Fallback\("([a-z_]+)"\)""").findAll(main).map { it.groupValues[1] }.toSet() + "ok"

    private fun scrape(): String {
        var text = ""
        withApp {
            val t = client.register().tokens.accessToken
            client.postJson("/v1/auth/login", loginBody(password = "not the password 1"))
            client.allowAi(t)
            client.say(t, client.newChat(t), "2 x eggs")
            text = client.get("/metrics").bodyAsText()
        }
        return text
    }

    @Test fun everyAlertHasASeveritySummaryAndAWorkingRunbook() {
        assertTrue(rules.size >= 15)
        rules.forEach { r ->
            val name = r["alert"].asText()
            assertTrue(r["labels"]["severity"].asText() in setOf("page", "warn"), name)
            assertTrue(r["annotations"]["summary"].asText().isNotBlank(), name)
            val (path, anchor) = r["annotations"]["runbook_url"].asText().substringAfter("/blob/main/").split("#").let { it[0] to it.getOrNull(1) }
            val file = File(root, path)
            assertTrue(file.exists(), "$name: $path")
            anchor?.let { a ->
                val headings = Regex("(?m)^## (.+)$").findAll(file.readText()).map { it.groupValues[1].lowercase().replace(Regex("[^a-z0-9 -]"), "").replace(' ', '-') }.toList()
                assertTrue(a in headings, "$name: #$a not in $path ($headings)")
            }
        }
        assertEquals(rules.size, rules.map { it["alert"].asText() }.toSet().size, "alert names are unique")
    }

    @Test fun everyMetricAndLabelValueNamedExists() {
        val metrics = scrape()
        val families = metrics.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringBefore('{').substringBefore(' ') }.toSet()
        exprs.forEach { (where, expr) ->
            Regex("""\b([a-z_][a-z0-9_]*)\{""").findAll(expr).map { it.groupValues[1] }.filter { it != "up" }.forEach { m ->
                assertTrue(m in families, "$where uses $m, which the server doesn't export")
            }
            // Audit actions and AI outcomes named in the rules are ones the code produces.
            Regex("""action=~?"([^"]+)"""").findAll(expr).flatMap { it.groupValues[1].split("|") }.forEach { a ->
                assertTrue(a in auditActions, "$where: no audit action \"$a\" (known: $auditActions)")
            }
            if ("smartcart_ai_calls_total" in expr) Regex("""outcome!?=~?"([^"]+)"""").findAll(expr).flatMap { it.groupValues[1].split("|") }.forEach { o ->
                assertTrue(o in aiOutcomes, "$where: no AI outcome \"$o\" (known: $aiOutcomes)")
            }
            // Status and outcome values for the task and handoff counters appear in the scrape (they're registered up front).
            for (family in listOf("smartcart_cart_tasks_total", "smartcart_handoff_redemptions_total")) if (family in expr) {
                Regex("""(status|outcome)!?=~?"([^"]+)"""").findAll(expr).flatMap { m -> m.groupValues[2].split("|").map { m.groupValues[1] to it } }.forEach { (label, v) ->
                    assertTrue(metrics.lines().any { it.startsWith(family) && "$label=\"$v\"" in it }, "$where: $family has no $label=\"$v\"")
                }
            }
        }
    }
}
