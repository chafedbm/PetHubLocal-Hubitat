import groovy.json.JsonSlurper

metadata {
    definition(name: "PetHubLocal Cat Flap", namespace: "local.pethublocal", author: "OpenAI", version: deviceVer()) {
        command "setFlapMode", [[name: "mode", type: "ENUM", constraints: ["unlocked", "keep in", "keep out", "locked"]]]
        command "setPetAccess", [[name: "pet ID", type: "STRING"],
                                 [name: "mode", type: "ENUM", constraints: ["normal", "indoor only"]]]
        command "setCurfewEnabled", [[name: "period", type: "ENUM", constraints: ["1", "2", "3", "4"]],
                                     [name: "enabled", type: "ENUM", constraints: ["on", "off"]]]
        command "setCurfewStart", [[name: "period", type: "ENUM", constraints: ["1", "2", "3", "4"]],
                                   [name: "time HH:mm", type: "STRING"]]
        command "setCurfewEnd", [[name: "period", type: "ENUM", constraints: ["1", "2", "3", "4"]],
                                 [name: "time HH:mm", type: "STRING"]]
        command "setCustomMode", [[name: "mode", type: "ENUM", constraints: ["doubleTag", "extendedRange", "nonSelectiveExit", "metalMode", "fastLocking"]],
                                  [name: "enabled", type: "ENUM", constraints: ["on", "off"]]]
        command "applyPetState", [[name: "stateJson", type: "STRING"]]
        command "markPending", [[name: "stateJson", type: "STRING"]]
        command "failPending"
        attribute "customModes", "string"
        attribute "doubleTag", "enum", ["on", "off"]
        attribute "extendedRange", "enum", ["on", "off"]
        attribute "nonSelectiveExit", "enum", ["on", "off"]
        attribute "metalMode", "enum", ["on", "off"]
        attribute "fastLocking", "enum", ["on", "off"]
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

String deviceVer() { "2.1.0" }

def setCustomMode(String mode, String enabled) {
    parent.requestFlapCustomMode(device.deviceNetworkId, mode, enabled)
}

def setFlapMode(String mode) { parent.requestFlapCommand(device.deviceNetworkId, "mode", "1", mode) }
def setPetAccess(String petId, String mode) { parent.requestDoorPetAccess(device.deviceNetworkId, petId, mode) }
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
    state.pending = [attribute: request.attribute.toString(), value: request.value.toString()]
    sendEvent(name: "syncStatus", value: "awaiting flap")
    runIn(90, "checkPending", [overwrite: true])
}

// Shared entry point used by the manager for bridge and hub status updates.
def applyPetState(String json) {
    Map update = new JsonSlurper().parseText(json) as Map
    update.each { key, value ->
        if (value != null && (key in ["flapMode", "mqttStatus", "hubStatus", "syncStatus", "petAccess", "registeredPets", "customModes", "doubleTag", "extendedRange", "nonSelectiveExit", "metalMode", "fastLocking"] ||
            key.toString() ==~ /curfew[1-4](Enabled|Start|End)/)) {
            sendEvent(name: key.toString(), value: value.toString())
        }
    }
    Map pending = state.pending as Map
    if (pending && update[pending.attribute] == pending.value) {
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
