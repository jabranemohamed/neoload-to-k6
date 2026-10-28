package com.neotys.k6.parser

import com.neotys.k6.model.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Path

class NeoLoadYamlParserTest {

    private val parser = NeoLoadYamlParser()

    @Test
    fun `should parse basic project with server and user path`() {
        val yaml = """
            name: Test Project
            servers:
            - name: api-server
              host: api.example.com
              scheme: https
            user-paths:
            - name: Simple Path
              actions:
                steps:
                - request:
                    url: /api/health
                    server: api-server
                    method: GET
        """.trimIndent()

        val result = parser.parseYaml(yaml)
        val project = result.project

        assertThat(project.name).isEqualTo("Test Project")
        assertThat(project.servers).hasSize(1)
        assertThat(project.servers[0].name).isEqualTo("api-server")
        assertThat(project.servers[0].host).isEqualTo("api.example.com")
        assertThat(project.userPaths).hasSize(1)
        assertThat(project.userPaths[0].name).isEqualTo("Simple Path")
        assertThat(project.userPaths[0].actions.steps).hasSize(1)
    }

    @Test
    fun `should parse request with extractors and assertions`() {
        val yaml = """
            user-paths:
            - name: Test
              actions:
                steps:
                - request:
                    name: Login
                    url: /api/login
                    method: POST
                    headers:
                    - name: Content-Type
                      value: application/json
                    body: '{"user":"test"}'
                    extractors:
                    - name: token
                      jsonpath: $.token
                      default: none
                    - name: csrfToken
                      regexp: "csrf=([a-z0-9]+)"
                    assertions:
                    - contains: token
                    - status-code: 200
        """.trimIndent()

        val result = parser.parseYaml(yaml)
        val request = (result.project.userPaths[0].actions.steps[0] as RequestStep).request

        assertThat(request.name).isEqualTo("Login")
        assertThat(request.method).isEqualTo(HttpMethod.POST)
        assertThat(request.headers).hasSize(1)
        assertThat(request.body).isEqualTo("{\"user\":\"test\"}")
        assertThat(request.extractors).hasSize(2)
        assertThat(request.extractors[0].name).isEqualTo("token")
        assertThat(request.extractors[0].jsonpath).isEqualTo("$.token")
        assertThat(request.extractors[0].strategy).isEqualTo(ExtractionStrategy.JSONPATH)
        assertThat(request.extractors[1].strategy).isEqualTo(ExtractionStrategy.REGEXP)
        assertThat(request.assertions).hasSize(2)
        assertThat(request.assertions[0].contains).isEqualTo("token")
        assertThat(request.assertions[1].statusCode).isEqualTo(200)
    }

    @Test
    fun `should parse variables of all types`() {
        val yaml = """
            variables:
            - name: constVar
              value: hello
            - name: fileVar
              path: data.csv
              column-names: [col1, col2]
            - name: counterVar
              start: 1
              end: 100
              increment: 5
            - name: randomVar
              min: 0
              max: 999
            - name: jsVar
              script: "return Date.now();"
        """.trimIndent()

        val result = parser.parseYaml(yaml)
        val vars = result.project.variables

        assertThat(vars).hasSize(5)
        assertThat(vars[0]).isInstanceOf(ConstantVariable::class.java)
        assertThat((vars[0] as ConstantVariable).value).isEqualTo("hello")
        assertThat(vars[1]).isInstanceOf(FileVariable::class.java)
        assertThat((vars[1] as FileVariable).columnNames).containsExactly("col1", "col2")
        assertThat(vars[2]).isInstanceOf(CounterVariable::class.java)
        assertThat(vars[3]).isInstanceOf(RandomNumberVariable::class.java)
        assertThat(vars[4]).isInstanceOf(JavaScriptVariable::class.java)
    }

    @Test
    fun `should parse transactions with nested steps`() {
        val yaml = """
            user-paths:
            - name: Test
              actions:
                steps:
                - transaction:
                    name: My Transaction
                    steps:
                    - request:
                        url: /page1
                        method: GET
                    - delay: 2s
                    - request:
                        url: /page2
                        method: GET
        """.trimIndent()

        val result = parser.parseYaml(yaml)
        val steps = result.project.userPaths[0].actions.steps
        assertThat(steps).hasSize(1)

        val tx = (steps[0] as TransactionStep).transaction
        assertThat(tx.name).isEqualTo("My Transaction")
        assertThat(tx.steps).hasSize(3)
        assertThat(tx.steps[0]).isInstanceOf(RequestStep::class.java)
        assertThat(tx.steps[1]).isInstanceOf(DelayStep::class.java)
        assertThat(tx.steps[2]).isInstanceOf(RequestStep::class.java)
    }

    @Test
    fun `should parse flow control structures`() {
        val yaml = """
            user-paths:
            - name: Test
              actions:
                steps:
                - loop:
                    name: Repeat 3 times
                    count: 3
                    steps:
                    - request:
                        url: /api/item
                        method: GET
                - if:
                    name: Check token
                    conditions:
                    - operand1: authToken
                      operator: exists
                    match: all
                    then:
                      steps:
                      - request:
                          url: /api/protected
                          method: GET
                    else:
                      steps:
                      - request:
                          url: /api/login
                          method: POST
        """.trimIndent()

        val result = parser.parseYaml(yaml)
        val steps = result.project.userPaths[0].actions.steps

        assertThat(steps).hasSize(2)
        assertThat(steps[0]).isInstanceOf(LoopStep::class.java)
        assertThat((steps[0] as LoopStep).loop.count).isEqualTo(3)
        assertThat(steps[1]).isInstanceOf(IfStep::class.java)
        assertThat((steps[1] as IfStep).ifThenElse.then.steps).hasSize(1)
        assertThat((steps[1] as IfStep).ifThenElse.elseContainer?.steps).hasSize(1)
    }

    @Test
    fun `should parse scenario with load policy`() {
        val yaml = """
            scenarios:
            - name: My Scenario
              populations:
              - name: Users
                constant-load:
                  users: 50
                  duration: 10m
        """.trimIndent()

        val result = parser.parseYaml(yaml)
        val scenario = result.project.scenarios[0]

        assertThat(scenario.name).isEqualTo("My Scenario")
        assertThat(scenario.populations).hasSize(1)
        assertThat(scenario.populations[0].loadPolicy).isInstanceOf(ConstantLoad::class.java)
        assertThat((scenario.populations[0].loadPolicy as ConstantLoad).users).isEqualTo(50)
    }

    @Test
    fun `should handle missing optional fields gracefully`() {
        val yaml = """
            user-paths:
            - name: Minimal
              actions:
                steps:
                - request:
                    url: /test
        """.trimIndent()

        val result = parser.parseYaml(yaml)
        val request = (result.project.userPaths[0].actions.steps[0] as RequestStep).request

        assertThat(request.method).isEqualTo(HttpMethod.GET) // default
        assertThat(request.headers).isEmpty()
        assertThat(request.body).isNull()
        assertThat(request.extractors).isEmpty()
        assertThat(request.assertions).isEmpty()
        assertThat(result.warnings).isEmpty()
    }
}
