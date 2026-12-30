import groovy.json.JsonSlurper

metadata {
    definition(name: "PetHubLocal Cat Flap", namespace: "local.pethublocal", author: "OpenAI", version: deviceVer()) {
        command "setFlapMode", [[name: "mode", type: "ENUM", constraints: ["unlocked", "keep in", "keep out", "locked"]]]
        command "setPetAccess", [[name: "pet ID", type: "STRING"],
                                 [name: "mode", type: "ENUM", constraints: ["normal", "indoor only"]]]
        command "setCurfew", [[name: "period", type: "ENUM", constraints: ["1", "2", "3", "4"]],
                              [name: "enabled", type: "ENUM", constraints: ["on", "off"]],
                              [name: "start (24-hour HH:mm)", type: "STRING"],
                              [name: "end (24-hour HH:mm)", type: "STRING"]]
        command "applyPetState", [[name: "stateJson", type: "STRING"]]
        command "markPending", [[name: "stateJson", type: "STRING"]]
        command "failPending"
        attribute "flapMode", "enum", ["unlocked", "keep in", "keep out", "locked", "unknown"]
        attribute "mqttStatus", "string"
        attribute "hubStatus", "string"
        attribute "syncStatus", "string"
        attribute "petAccess", "string"
        attribute "registeredPets", "string"
        attribute "curfew1Enabled", "enum", ["on", "off"]
        attribute "curfew2Enabled", "enum", ["on", "off"]
        attribute "curfew3Enabled", "enum", ["on", "off"]
        attribute "curfew4Enabled", "enum", ["on", "off"]
        attribute "curfew1Start", "string"
        attribute "curfew2Start", "string"
        attribute "curfew3Start", "string"
        attribute "curfew4Start", "string"
        attribute "curfew1End", "string"
        attribute "curfew2End", "string"
        attribute "curfew3End", "string"
        attribute "curfew4End", "string"
    }
}

String deviceVer() { "2.2.0" }

def setFlapMode(String mode) { parent.requestFlapCommand(device.deviceNetworkId, "mode", "1", mode) }
def setPetAccess(String petId, String mode) { parent.requestDoorPetAccess(device.deviceNetworkId, petId, mode) }
def setCurfew(String period, String enabled, String start, String end) {
    parent.requestCurfew(device.deviceNetworkId, period, enabled, start, end)
}

def setCurfewEnabled(String period, String enabled) {
    parent.requestFlapCommand(device.deviceNetworkId, "enabled", period, enabled)
}
def setCurfewStart(String period, String time) {
    parent.requestFlapCommand(device.deviceNetworkId, "start", period, time)
}
def setCurfewEnd(String period, String time) {
    parent.requestFlapCommand(device.deviceNetworkId, "end", period, time)
}

def markPending(String json) {
    Map request = new JsonSlurper().parseText(json) as Map
    state.pending = request.values instanceof Map ? [values: request.values] :
        [attribute: request.attribute.toString(), value: request.value.toString()]
    sendEvent(name: "syncStatus", value: "awaiting flap")
    runIn(90, "checkPending", [overwrite: true])
}

// Shared entry point used by the manager for bridge and hub status updates.
def applyPetState(String json) {
    Map update = new JsonSlurper().parseText(json) as Map
    update.each { key, value ->
        if (value != null && (key in ["flapMode", "mqttStatus", "hubStatus", "syncStatus", "petAccess", "registeredPets"] ||
            key.toString() ==~ /curfew[1-4](Enabled|Start|End)/)) {
            sendEvent(name: key.toString(), value: value.toString())
        }
    }
    Map pending = state.pending as Map
    boolean confirmed = pending?.values ? pending.values.every { key, value -> update[key] == value } :
        pending && update[pending.attribute] == pending.value
    if (confirmed) {
        state.remove("pending")
        unschedule("checkPending")
        sendEvent(name: "syncStatus", value: "state reported")
    }
}

def checkPending() {
    if (state.pending) {
        state.remove("pending")
        sendEvent(name: "syncStatus", value: "confirmation timed out")
    }
}

def failPending() {
    state.remove("pending")
    unschedule("checkPending")
    sendEvent(name: "syncStatus", value: "command failed")
}
