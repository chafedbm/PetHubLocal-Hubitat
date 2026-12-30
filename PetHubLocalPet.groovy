import groovy.json.JsonSlurper

metadata {
    definition(name: "PetHubLocal Pet", namespace: "local.pethublocal", author: "OpenAI", version: deviceVer()) {
        capability "PresenceSensor"
        capability "Switch"
        command "setAccessMode", [[name: "mode", type: "ENUM", constraints: ["normal", "indoor only"]]]
        command "applyPetState", [[name: "stateJson", type: "STRING"]]
        command "markPending", [[name: "desired", type: "STRING"]]
        command "failPending"
        attribute "accessMode", "enum", ["normal", "indoor only", "mixed", "unknown"]
        attribute "locationState", "enum", ["inside", "outside", "unknown"]
        attribute "syncStatus", "string"
        attribute "mqttStatus", "string"
        attribute "hubStatus", "string"
        attribute "lastActivity", "string"
        attribute "lastDoor", "string"
    }
}

String deviceVer() { "3.0.1" }

def on() { parent.requestIndoorOnly(device.deviceNetworkId, true) }
def off() { parent.requestIndoorOnly(device.deviceNetworkId, false) }
def setAccessMode(String mode) {
    if (mode == "indoor only") on()
    else if (mode == "normal") off()
}

def markPending(String desired) {
    if (!(desired in ["on", "off"])) return
    state.pending = desired
    sendEvent(name: "syncStatus", value: "awaiting flap")
    runIn(90, "checkPending", [overwrite: true])
}

def applyPetState(String stateJson) {
    Map update = new JsonSlurper().parseText(stateJson) as Map
    ["presence", "locationState", "accessMode", "mqttStatus", "hubStatus", "lastActivity", "lastDoor", "syncStatus"].each { key ->
        if (update.containsKey(key) && update[key] != null) sendEvent(name: key, value: update[key].toString())
    }
    if (update.accessMode in ["normal", "indoor only"]) {
        String value = update.accessMode == "indoor only" ? "on" : "off"
        sendEvent(name: "switch", value: value)
        if (update.syncStatus == "awaiting flap") return
        if (state.pending == value) {
            state.remove("pending")
            unschedule("checkPending")
            sendEvent(name: "syncStatus", value: "state reported")
        } else if (!state.pending) {
            sendEvent(name: "syncStatus", value: "state reported")
        }
    } else if (update.accessMode == "mixed") {
        sendEvent(name: "switch", value: "off")
        if (!state.pending && !update.syncStatus) sendEvent(name: "syncStatus", value: "state reported")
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
