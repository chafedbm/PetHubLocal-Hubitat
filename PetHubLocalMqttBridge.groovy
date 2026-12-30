import groovy.json.JsonOutput

metadata {
    definition(name: "PetHubLocal MQTT Bridge", namespace: "local.pethublocal", author: "OpenAI", version: deviceVer()) {
        capability "Initialize"
        command "connectBroker"
        command "connectBrokerForTest", [[name: "testId", type: "STRING"]]
        command "disconnectBroker"
        command "publishInsideOnly", [[name: "mac", type: "STRING"], [name: "petId", type: "STRING"],
                                      [name: "enabled", type: "STRING"]]
        command "publishFlapCommand", [[name: "mac", type: "STRING"], [name: "action", type: "STRING"],
                                      [name: "slot", type: "STRING"], [name: "value", type: "STRING"]]
        attribute "mqttStatus", "string"
        attribute "connectionDeadline", "number"
        attribute "connectionTestResult", "string"
    }
}

String deviceVer() { "2.1.3" }

private Integer connectionTimeoutSeconds() { 10 }

def initialize() { connectBroker() }
def installed() { }
def updated() { connectBroker() }
def uninstalled() { disconnectBroker() }

def connectBroker() { startBrokerConnection(null) }

def connectBrokerForTest(String testId) {
    if (!(testId ==~ /[0-9]{1,18}-[0-9]{1,10}/)) return
    startBrokerConnection(testId)
}

private void startBrokerConnection(String testId) {
    unschedule()
    state.subscribed = false
    state.activeTestId = null
    try { interfaces.mqtt.disconnect() } catch (Exception ignored) { }
    state.activeTestId = testId
    reportStatus("connecting")
    try {
        Map config = parent.brokerConfig() as Map
        if (!config.url || !config.user || !config.password) {
            reportStatus("configuration required")
            return
        }
        if (!validBrokerUrl(config.url.toString())) {
            reportStatus("invalid broker URL")
            return
        }
        Long attempt = ((state.connectionAttempt ?: 0) as Long) + 1L
        state.connectionAttempt = attempt
        Long deadline = now() + connectionTimeoutSeconds() * 1000L
        state.connectionDeadline = deadline
        sendEvent(name: "connectionDeadline", value: deadline)
        runIn(connectionTimeoutSeconds(), "connectionWatchdog", [overwrite: true, data: [attempt: attempt]])
        runEvery1Minute("checkConnection")
        interfaces.mqtt.connect(config.url, "Hubitat-PHL-" + device.id, config.user, config.password)
        if (state.mqttPhase == "connecting" && now() >= deadline) {
            expireConnectionAttempt(attempt)
            return
        }
        runIn(2, "subscribeTopics", [overwrite: true])
    } catch (Exception e) {
        if (state.mqttPhase == "connecting" && now() >= ((state.connectionDeadline ?: 0) as Long)) {
            expireConnectionAttempt(state.connectionAttempt as Long)
        } else {
            reportStatus(mqttFailureStatus(e.message))
        }
        log.warn "PetHubLocal MQTT connection failed (" + e.class.simpleName + ")"
        runEvery1Minute("checkConnection")
    }
}

def connectionWatchdog(Map data) {
    if ((data?.attempt as Long) != (state.connectionAttempt as Long) || state.mqttPhase != "connecting") return
    if (interfaces.mqtt.isConnected()) subscribeTopics()
    else expireConnectionAttempt(data.attempt as Long)
}

private void expireConnectionAttempt(Long attempt) {
    if (attempt != (state.connectionAttempt as Long) || state.mqttPhase != "connecting") return
    state.subscribed = false
    reportStatus("connection timed out")
    try { interfaces.mqtt.disconnect() } catch (Exception ignored) { }
}

private boolean validBrokerUrl(String value) {
    try {
        URI uri = new URI(value)
        return uri.scheme == "tcp" && uri.host && uri.port >= 1 && uri.port <= 65535 &&
            !uri.userInfo && !uri.query && !uri.fragment && !uri.path
    } catch (Exception ignored) {
        return false
    }
}

def subscribeTopics() {
    if (!interfaces.mqtt.isConnected()) return
    if (state.mqttPhase != "connecting" && state.mqttPhase != "connected") return
    try {
        Map config = parent.brokerConfig() as Map
        config.topics.each { interfaces.mqtt.subscribe(it.toString()) }
        state.subscribed = true
        reportStatus("connected")
    } catch (Exception e) {
        state.subscribed = false
        reportStatus("subscription failed")
        log.warn "PetHubLocal MQTT subscription failed (" + e.class.simpleName + ")"
    }
}

def checkConnection() {
    if (state.mqttPhase == "connecting") {
        if (now() < ((state.connectionDeadline ?: 0) as Long)) return
        connectionWatchdog([attempt: state.connectionAttempt])
        return
    }
    if (!interfaces.mqtt.isConnected()) connectBroker()
    else if (!state.subscribed) subscribeTopics()
}

def mqttClientStatus(String status) {
    if (status?.startsWith("Error")) {
        if (state.mqttPhase == "connection timed out") return
        state.subscribed = false
        reportStatus(mqttFailureStatus(status))
        runIn(10, "checkConnection", [overwrite: true])
    } else if (status?.startsWith("Status: Connection succeeded")) {
        if (state.mqttPhase == "connection timed out") {
            try { interfaces.mqtt.disconnect() } catch (Exception ignored) { }
            return
        }
        runIn(2, "subscribeTopics", [overwrite: true])
    }
}

private String mqttFailureStatus(String detail) {
    String message = (detail ?: "").toLowerCase(Locale.ROOT)
    if (["bad user name or password", "bad username or password", "not authorized", "not authorised",
         "unauthorized", "authentication failed", "bad credentials"].any { message.contains(it) }) {
        return "authentication rejected"
    }
    return "connection failed"
}

def parse(String message) {
    try {
        Map parsed = interfaces.mqtt.parseMessage(message)
        parent.receiveMqtt(parsed.topic.toString(), parsed.payload.toString())
    } catch (Exception e) {
        log.warn "PetHubLocal MQTT message failed (" + e.class.simpleName + ")"
    }
}

def publishInsideOnly(String mac, String petId, String enabled) {
    if (!(mac ==~ /[0-9A-F]{16}/) || !(petId ==~ /[0-9]+/) || !(enabled in ["true", "false"])) {
        throw new IllegalArgumentException("Invalid command")
    }
    if (!interfaces.mqtt.isConnected()) throw new IllegalStateException("MQTT disconnected")
    Map config = parent.brokerConfig() as Map
    String topic = config.base + "/api/device/" + mac + "/setinsideonly"
    String payload = JsonOutput.toJson([pet_id: petId.toLong(), inside_only: enabled == "true"])
    interfaces.mqtt.publish(topic, payload, 1, false)
}

def publishFlapCommand(String mac, String action, String slot, String value) {
    if (!(mac ==~ /[0-9A-F]{16}/) || !(slot in ["1", "2", "3", "4"])) {
        throw new IllegalArgumentException("Invalid flap command")
    }
    String suffix
    Map body
    if (action == "mode" && value in ["unlocked", "keep in", "keep out", "locked"]) {
        Map modes = ["unlocked": "unlocked", "keep in": "keepin", "keep out": "keepout", "locked": "locked"]
        suffix = "setlockstate"
        body = [lockstate: modes[value], send: true]
    } else if (action == "enabled" && value in ["on", "off"]) {
        suffix = "setcurfew"
        body = [slot: slot.toInteger(), enabled: value == "on"]
    } else if (action in ["start", "end"] && value ==~ /(?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]/) {
        suffix = "setcurfew"
        body = [slot: slot.toInteger(), (action): value]
    } else throw new IllegalArgumentException("Invalid flap command")
    if (!interfaces.mqtt.isConnected()) throw new IllegalStateException("MQTT disconnected")
    Map config = parent.brokerConfig() as Map
    interfaces.mqtt.publish(config.base + "/api/device/" + mac + "/" + suffix, JsonOutput.toJson(body), 1, false)
}

def disconnectBroker() {
    unschedule()
    state.subscribed = false
    state.activeTestId = null
    try { interfaces.mqtt.disconnect() } catch (Exception ignored) { }
    reportStatus("disconnected")
}

private void reportStatus(String value) {
    state.mqttPhase = value
    sendEvent(name: "mqttStatus", value: value)
    if (state.activeTestId && value != "connecting") {
        sendEvent(name: "connectionTestResult", value: JsonOutput.toJson([id: state.activeTestId, status: value]))
        state.activeTestId = null
    }
    try { parent.bridgeStatus(value) } catch (Exception ignored) { }
}
