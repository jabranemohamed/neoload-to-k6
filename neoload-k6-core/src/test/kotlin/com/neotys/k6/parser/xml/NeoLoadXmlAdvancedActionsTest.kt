package com.neotys.k6.parser.xml

import com.neotys.k6.converter.LiveConverter
import com.neotys.k6.generator.K6Generator
import com.neotys.k6.model.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * NeoLoad advanced actions of the native format: SQL Connection / SQL / SQL Disconnection
 * (as in a real PostgreSQL project) and KafkaSendAction with SASL_SSL + Avro.
 */
class NeoLoadXmlAdvancedActionsTest {

    @TempDir
    lateinit var tempDir: Path

    private fun writeProject(): Path {
        val dir = tempDir.resolve("Advanced")
        Files.createDirectories(dir)
        dir.resolve("Advanced.nlp").writeText("project.name=Advanced\nproject.config.path=repository.xml\n")
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <variable-counter inc="1" max="20000000" name="idxA" order="1" policy="5" range="1" starting="10000236" uid="v-idx" whenOutOfValues="CYCLE_VALUES"/>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="SQL Path">
                <init-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="sql-conn"/>
                </init-container>
                <actions-container clearUserIterationDataMode="AUTO" element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="tx-insert"/>
                  <weighted-embedded-action uid="sql-select"/>
                  <weighted-embedded-action uid="sql-use"/>
                </actions-container>
                <end-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="sql-disc"/>
                </end-container>
              </virtual-user>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Kafka Path">
                <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                <actions-container clearUserIterationDataMode="AUTO" element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="kafka-send"/>
                </actions-container>
                <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
              </virtual-user>
              <custom-action actionType="SQL Connection" isHit="false" name="sql_connection_1" uid="sql-conn">
                <custom-action-parameter name="connectionName" type="TEXT" value="mac"/>
                <custom-action-parameter name="connectionURL" type="TEXT" value="jdbc:postgresql://db.example.net:5432/mac?sslmode=require"/>
                <custom-action-parameter name="connection.user" type="TEXT" value="mac"/>
                <encrypted-custom-action-parameter name="connection.password" type="PASSWORD" value="AAAAencrypted==${'$'}3"/>
              </custom-action>
              <basic-logical-action-container element-number="1" execution-type="0" name="TR_01 — insert" uid="tx-insert" weightsEnabled="false">
                <weighted-embedded-action uid="sql-insert"/>
              </basic-logical-action-container>
              <custom-action actionType="SQL" isHit="false" name="TR_01_SP — points de service" uid="sql-insert">
                <custom-action-parameter name="type" type="TEXT" value="UPDATE"/>
                <custom-action-parameter name="connectionName" type="TEXT" value="mac"/>
                <custom-action-parameter name="sqlStatement" type="TEXT" value="INSERT INTO t_d1_sp (id) VALUES ('PC90${'$'}{idxA}');"/>
                <custom-action-parameter name="variableName" type="TEXT" value=""/>
              </custom-action>
              <custom-action actionType="SQL" isHit="false" name="Verification" uid="sql-select">
                <custom-action-parameter name="type" type="TEXT" value="QUERY"/>
                <custom-action-parameter name="connectionName" type="TEXT" value="mac"/>
                <custom-action-parameter name="sqlStatement" type="TEXT" value="SELECT COUNT(*) AS nb FROM t_d1_sp WHERE id LIKE 'PC90${'$'}{idxA}%'"/>
                <custom-action-parameter name="variableName" type="TEXT" value="records"/>
              </custom-action>
              <custom-action actionType="SQL" isHit="false" name="Use result" uid="sql-use">
                <custom-action-parameter name="type" type="TEXT" value="QUERY"/>
                <custom-action-parameter name="connectionName" type="TEXT" value="mac"/>
                <custom-action-parameter name="sqlStatement" type="TEXT" value="SELECT ${'$'}{records_nb} AS total, '${'$'}{records}' AS first"/>
              </custom-action>
              <custom-action actionType="SQL Disconnection" isHit="false" name="sql_disconnection" uid="sql-disc">
                <custom-action-parameter name="connectionName" type="TEXT" value="mac"/>
              </custom-action>
              <custom-action actionType="KafkaSendAction" isHit="true" name="Message" uid="kafka-send">
                <custom-action-parameter name="bootstrap.servers" type="TEXT" value="broker.example.net:9093"/>
                <custom-action-parameter name="schema.registry.url" type="TEXT" value="https://registry.example.net:8481"/>
                <custom-action-parameter name="sasl.jaas.config" type="TEXT" value="org.apache.kafka.common.security.plain.PlainLoginModule required username=&quot;svc-user&quot; password=&quot;s3cr3t&quot;;"/>
                <custom-action-parameter name="sasl.mechanism" type="TEXT" value="PLAIN"/>
                <custom-action-parameter name="security.protocol" type="TEXT" value="SASL_SSL"/>
                <custom-action-parameter name="ssl.truststore.location" type="TEXT" value="${'$'}{NL-CustomResources}/kafka.client.keystore.jks"/>
                <custom-action-parameter name="topic" type="TEXT" value="h2.grdf.pce.v1"/>
                <custom-action-parameter name="key" type="TEXT" value="${'$'}{idxA}"/>
                <custom-action-parameter name="headers" type="TEXT" value="evenement=CHANGEMENT_ADRESSE,origine=a\=b\,c"/>
                <custom-action-parameter name="acks" type="TEXT" value="all"/>
                <custom-action-parameter name="key.serializer" type="TEXT" value="org.apache.kafka.common.serialization.StringSerializer"/>
                <custom-action-parameter name="value.serializer" type="TEXT" value="io.confluent.kafka.serializers.KafkaAvroSerializer"/>
                <custom-action-parameter name="value" type="TEXT" value="{&quot;code_postal&quot;:&quot;57463&quot;,&quot;idx&quot;:&quot;${'$'}{idxA}&quot;}"/>
              </custom-action>
              <population uid="Pop">
                <split factor="50.0" virtualUserUid="SQL Path"/>
                <split factor="50.0" virtualUserUid="Kafka Path"/>
              </population>
            </repository>
        """.trimIndent())
        return dir
    }

    @Test
    fun `should parse SQL advanced actions and counter bounds`() {
        val result = NeoLoadXmlParser().parse(writeProject())
        val sqlPath = result.project.userPaths.first { it.name == "SQL Path" }

        val conn = sqlPath.init!!.steps.single() as SqlConnectionStep
        assertThat(conn.connectionName).isEqualTo("mac")
        assertThat(conn.connectionUrl).startsWith("jdbc:postgresql://db.example.net:5432/mac")
        assertThat(conn.user).isEqualTo("mac")
        assertThat(conn.password).isNull()
        assertThat(conn.passwordEncrypted).isTrue()

        val insert = (sqlPath.actions.steps[0] as TransactionStep).transaction.steps.single() as SqlStatementStep
        assertThat(insert.type).isEqualTo(SqlStatementType.UPDATE)
        assertThat(insert.variableName).isNull()
        val select = sqlPath.actions.steps[1] as SqlStatementStep
        assertThat(select.type).isEqualTo(SqlStatementType.QUERY)
        assertThat(select.variableName).isEqualTo("records")
        assertThat(sqlPath.end!!.steps.single()).isInstanceOf(SqlDisconnectionStep::class.java)

        val counter = result.project.variables.filterIsInstance<CounterVariable>().single()
        assertThat(counter.start).isEqualTo(10000236)
        assertThat(counter.end).isEqualTo(20000000)
    }

    @Test
    fun `should parse Kafka security, headers and serializers`() {
        val result = NeoLoadXmlParser().parse(writeProject())
        val kafka = result.project.userPaths.first { it.name == "Kafka Path" }.actions.steps.single() as KafkaSendStep

        assertThat(kafka.topic).isEqualTo("h2.grdf.pce.v1")
        assertThat(kafka.securityProtocol).isEqualTo("SASL_SSL")
        assertThat(kafka.saslMechanism).isEqualTo("PLAIN")
        assertThat(kafka.saslUsername).isEqualTo("svc-user")
        assertThat(kafka.saslPassword).isEqualTo("s3cr3t")
        assertThat(kafka.usesTls).isTrue()
        assertThat(kafka.usesAvroValue).isTrue()
        assertThat(kafka.usesAvroKey).isFalse()
        assertThat(kafka.headers).containsExactly(
            java.util.Map.entry("evenement", "CHANGEMENT_ADRESSE"),
            java.util.Map.entry("origine", "a=b,c"),
        )
        assertThat(kafka.acks).isEqualTo("all")
        assertThat(kafka.schemaRegistryUrl).isEqualTo("https://registry.example.net:8481")
    }

    @Test
    fun `should generate xk6-sql code with env credentials, timed wrappers and NeoLoad result variables`() {
        val project = NeoLoadXmlParser().parse(writeProject()).project
        val script = K6Generator().generate(project.userPaths.first { it.name == "SQL Path" }, project)

        assertThat(script.needsSql).isTrue()
        assertThat(script.sqlDrivers).containsExactly("postgres")
        assertThat(script.content).contains("import sql from 'k6/x/sql';")
        assertThat(script.content).contains("import driver_postgres from 'k6/x/sql/driver/postgres';")
        assertThat(script.content).contains("const DB_MAC_PASSWORD = __ENV.DB_MAC_PASSWORD || '';")
        assertThat(script.content).doesNotContain("AAAAencrypted")
        assertThat(script.content).contains("postgres://${'$'}{DB_MAC_USER}:${'$'}{encodeURIComponent(DB_MAC_PASSWORD)}@db.example.net:5432/mac?sslmode=require")
        assertThat(script.content).contains("const db_mac = sql.open(driver_postgres, DB_MAC_DSN);")
        assertThat(script.content).contains("sqlExec(db_mac, 'TR_01_SP — points de service', `INSERT INTO t_d1_sp (id) VALUES ('PC90${'$'}{counter_idxA()}');`);")
        assertThat(script.content).contains("const rows1 = sqlQuery(db_mac, 'Verification',")
        assertThat(script.content).contains("sqlVariables(ctx, 'records', rows1);")
        // ${records_nb} / ${records} in a later statement resolve to the NeoLoad-style result variables
        assertThat(script.content).contains("SELECT ${'$'}{ctx['records_nb']} AS total, '${'$'}{ctx['records']}' AS first")
        assertThat(script.content).contains("db_mac.close();")
        assertThat(script.content).contains("new Trend('sql_duration', true)")
        // counter bounds from the native attributes
        assertThat(script.content).contains("let val = 10000235;")
    }

    @Test
    fun `should generate xk6-kafka code with SASL_SSL, schema registry Avro and headers`() {
        val project = NeoLoadXmlParser().parse(writeProject()).project
        val script = K6Generator().generate(project.userPaths.first { it.name == "Kafka Path" }, project)

        assertThat(script.needsKafka).isTrue()
        assertThat(script.content).contains("import { Producer, SASL_PLAIN, SCHEMA_TYPE_AVRO, SCHEMA_TYPE_STRING, SchemaRegistry, TLS_1_2 } from 'k6/x/kafka';")
        assertThat(script.content).contains("const KAFKA_SASL_USERNAME = __ENV.KAFKA_SASL_USERNAME || 'svc-user';")
        assertThat(script.content).doesNotContain("s3cr3t")
        assertThat(script.content).contains("algorithm: SASL_PLAIN")
        assertThat(script.content).contains("enableTls: true,")
        assertThat(script.content).contains("new SchemaRegistry({ url: SCHEMA_REGISTRY_URL, tls: KAFKA_TLS, basicAuth:")
        assertThat(script.content).contains("requiredAcks: -1,")
        assertThat(script.content).contains("sasl: KAFKA_SASL,")
        assertThat(script.content).contains("tls: KAFKA_TLS,")
        assertThat(script.content).contains("key: schemaRegistry.serialize({ data: `${'$'}{counter_idxA()}`, schemaType: SCHEMA_TYPE_STRING })")
        assertThat(script.content).contains("schema: schemaRegistry.getSchema({ subject: 'h2.grdf.pce.v1-value' })")
        assertThat(script.content).contains("schemaType: SCHEMA_TYPE_AVRO,")
        assertThat(script.content).contains("'evenement': 'CHANGEMENT_ADRESSE',")
        assertThat(script.content).contains("'origine': 'a=b,c',")
        assertThat(script.warnings).anyMatch { it.contains("KAFKA_SASL_PASSWORD") }
    }

    @Test
    fun `live converter should report the protocols of each user path`() {
        val converter = LiveConverter()
        val loaded = converter.load(writeProject())

        assertThat(loaded.protocolsOf("SQL Path")).containsExactly(LiveConverter.Protocol.SQL)
        assertThat(loaded.protocolsOf("Kafka Path")).containsExactly(LiveConverter.Protocol.KAFKA)
        assertThat(loaded.userPathsUsing(LiveConverter.Protocol.SQL)).containsExactly("SQL Path")
        assertThat(loaded.userPathsUsing(LiveConverter.Protocol.HTTP)).isEmpty()

        val live = converter.convert(loaded, "SQL Path")
        assertThat(live.protocols).containsExactly(LiveConverter.Protocol.SQL)
        assertThat(live.sqlDrivers).containsExactly("postgres")
        val kinds = live.nodes.flatMap { n -> listOf(n) + n.children.flatMap { c -> listOf(c) + c.children } }.map { it.kind }
        assertThat(kinds).contains("sql-connection", "sql", "sql-disconnection")
        assertThat(live.content).doesNotContain("@nl:")

        // Configuration blocks are mapped too (tinted regions in the GUI): connections + credentials
        val sqlConfig = live.nodes.first { it.kind == "sql-config" }
        val connection = sqlConfig.children.first { it.kind == "sql-connection-config" }
        assertThat(connection.name).isEqualTo("Connexion mac")
        val credentials = connection.children.first { it.kind == "sql-credentials" }
        val credentialLines = live.content.lines().subList(credentials.startLine - 1, credentials.endLine)
        assertThat(credentialLines).allMatch { it.contains("DB_MAC_USER") || it.contains("DB_MAC_PASSWORD") }
        assertThat(sqlConfig.children.map { it.kind }).contains("sql-helpers")

        val kafka = converter.convert(loaded, "Kafka Path")
        val kafkaConfig = kafka.nodes.first { it.kind == "kafka-config" }
        assertThat(kafkaConfig.children.map { it.kind }).containsExactly("kafka-brokers", "kafka-credentials", "kafka-tls", "kafka-registry", "kafka-producer")
        val sasl = kafkaConfig.children.first { it.kind == "kafka-credentials" }
        assertThat(kafka.content.lines()[sasl.startLine - 1]).contains("KAFKA_SASL_USERNAME")
        assertThat(kafka.content.lines()[sasl.endLine - 1]).contains("const KAFKA_SASL =")
    }
}
