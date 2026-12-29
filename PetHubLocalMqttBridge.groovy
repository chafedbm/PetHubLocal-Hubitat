import groovy.json.JsonOutput

metadata {
    definition(name: "PetHubLocal MQTT Bridge", namespace: "local.pethublocal", author: "OpenAI", version: deviceVer()) {
        capability "Initialize"
        command "connectBroker"
        command "disconnectBroker"
        command "publishInsideOnly", [[name: "mac", type: "STRING"], [name: "petId", type: "STRING"],
                                      [name: "enabled", type: "STRING"]]
        command "publishFlapCommand", [[name: "mac", type: "STRING"], [name: "action", type: "STRING"],
                                      [name: "slot", type: "STRING"], [name: "value", type: "STRING"]]
        attribute "mqttStatus", "string"
    }
}

String deviceVer() { "2.1.0" }

def initialize() { connectBroker() }
def installed() { }
def updated() { connectBroker() }
def uninstalled() { disconnectBroker() }

def connectBroker() {
    unschedule()
    state.subscribed = false
    try { interfaces.mqtt.disconnect() } catch (Exception ignored) { }
    try {
        Map config = parent.brokerConfig() as Map
        if (!config.url || !config.user || !config.password) {
            reportStatus("configuration required")
            return
        }
        interfaces.mqtt.connect(config.url, "Hubitat-PHL-" + device.id, config.user, config.password)
        reportStatus("connecting")
        runIn(2, "subscribeTopics", [overwrite: true])
        runEvery1Minute("checkConnection")
    } catch (Exception e) {
        reportStatus("connection failed")
        log.warn "PetHubLocal MQTT connection failed (" + e.class.simpleName + ")"
        runEvery1Minute("checkConnection")
    }
}

def subscribeTopics() {
    if (!interfaces.mqtt.isConnected()) return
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
    if (!interfaces.mqtt.isConnected()) connectBroker()
    else if (!state.subscribed) subscribeTopics()
}

def mqttClientStatus(String status) {
    if (status?.startsWith("Error")) {
        state.subscribed = false
        reportStatus("disconnected")
        runIn(10, "checkConnection", [overwrite: true])
    } else if (status?.startsWith("Status: Connection succeeded")) {
        runIn(2, "subscribeTopics", [overwrite: true])
    }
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
    try { interfaces.mqtt.disconnect() } catch (Exception ignored) { }
    reportStatus("disconnected")
}

private void reportStatus(String value) {
    sendEvent(name: "mqttStatus", value: value)
    try { parent.bridgeStatus(value) } catch (Exception ignored) { }
}
