import groovy.json.JsonOutput
import groovy.json.JsonSlurper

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
        command "requestIndoorOnly", [[name: "device network ID", type: "STRING"], [name: "enabled", type: "BOOL"]]
        command "requestDoorPetAccess", [[name: "device network ID", type: "STRING"], [name: "pet ID", type: "STRING"], [name: "mode", type: "STRING"]]
        command "requestCurfew", [[name: "device network ID", type: "STRING"], [name: "period", type: "STRING"],
                                  [name: "enabled", type: "STRING"], [name: "start", type: "STRING"], [name: "end", type: "STRING"]]
        command "requestFlapCommand", [[name: "device network ID", type: "STRING"], [name: "action", type: "STRING"], [name: "slot", type: "STRING"], [name: "value", type: "STRING"]]
        attribute "mqttStatus", "string"
        attribute "connectionDeadline", "number"
        attribute "connectionTestResult", "string"
    }
}

String deviceVer() { "3.1.1" }

private Integer connectionTimeoutSeconds() { 5 }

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
        receiveMqtt(parsed.topic.toString(), parsed.payload.toString())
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
    try { bridgeStatus(value) } catch (Exception ignored) { }
}

private String integrationId() { device.deviceNetworkId.tokenize("-")[1] }
private String bridgeDni() { device.deviceNetworkId }
private String baseTopic() { parent.brokerConfig().base.toString() }
private String doorKey(String hub, String door) { hub + "-" + door }
private String petDni(String pet) { "PHLP-" + integrationId() + "-" + pet }
private boolean hexId(Object value) { value != null && value.toString() ==~ /[0-9A-F]{16}/ }
private boolean numericId(Object value) { value != null && value.toString() ==~ /[0-9]+/ }


def receiveMqtt(String topic, String payload) {
    String prefix = baseTopic() + "/"
    if (!topic?.startsWith(prefix)) return
    List parts = topic.substring(prefix.length()).tokenize("/")
    try {
        if (parts.size() == 4 && parts[0] == "ha" && parts[1] == "hub" && parts[3] == "LWT" && hexId(parts[2])) {
            Map hubs = (state.hubs ?: [:]) as Map
            hubs[parts[2]] = payload == "online"
            state.hubs = hubs
            getChildDevices().findAll { it.deviceNetworkId.startsWith("PHLD-" + integrationId() + "-" + parts[2] + "-") }.each {
                updatePet(it, [hubStatus: payload == "online" ? "online" : "offline"])
            }
            refreshAllPets()
            return
        }
        Map data = new JsonSlurper().parseText(payload) as Map
        if (parts.size() == 4 && parts[0] == "config" && parts[1] == "pets" && parts[3] == "config" && numericId(parts[2])) {
            Map names = (state.petNames ?: [:]) as Map
            names[parts[2]] = data.name?.toString() ?: ("Pet " + parts[2])
            state.petNames = names
            ensurePet(parts[2])
            refreshLabels()
        } else if (parts.size() == 5 && parts[0] == "config" && parts[1] == "devices" &&
                   parts[4] == "config" && hexId(parts[2]) && numericId(parts[3]) && data.device_type == 6) {
            String hub = parts[2], door = parts[3]
            String mac = data.mac?.toString()?.replaceAll(":", "")?.toUpperCase()
            if (!hexId(mac)) return
            Map slots = [:]
            Map requests = [:]
            (data.tag_slots ?: []).findAll { it.confirmed == true && numericId(it.pet_id) }.each {
                String pet = it.pet_id.toString()
                slots[pet] = it.lock_state == 3 ? "indoor only" : it.lock_state == 2 ? "normal" : "unknown"
                if (it.lock_state_req in [2, 3] && it.lock_state_req != it.lock_state) {
                    requests[pet] = it.lock_state_req == 3 ? "indoor only" : "normal"
                }
            }
            Map doors = (state.doors ?: [:]) as Map
            Map oldSlots = (doors[doorKey(hub, door)]?.slots ?: [:]) as Map
            doors[doorKey(hub, door)] = [mac: mac, name: data.name?.toString() ?: ("Flap " + door),
                mode: flapMode(data.device_config?.lock_state ?: data.lock_state), slots: slots, requests: requests]
            state.doors = doors
            def flap = ensureDoor(hub, door, doors[doorKey(hub, door)].name)
            Map flapUpdate = [flapMode: flapMode(data.device_config?.lock_state ?: data.lock_state),
                hubStatus: state.hubs?.get(hub) == true ? "online" : "unknown",
                petAccess: doorPetAccessJson(slots)]
            (data.device_config?.curfews ?: []).take(4).eachWithIndex { curfew, index ->
                String key = "curfew" + (index + 1)
                flapUpdate[key + "Enabled"] = curfew.enabled == true ? "on" : "off"
                flapUpdate[key + "Start"] = String.format("%02d:%02d:00", curfew.start_hour ?: 0, curfew.start_minute ?: 0)
                flapUpdate[key + "End"] = String.format("%02d:%02d:00", curfew.end_hour ?: 0, curfew.end_minute ?: 0)
            }
            updatePet(flap, flapUpdate)
            (slots.keySet() + oldSlots.keySet()).each { pet ->
                ensurePet(pet.toString())
                refreshPetAccess(pet.toString())
            }
            refreshLabels()
        } else if (parts.size() == 7 && parts[0] == "config" && parts[1] == "pets" &&
                   parts[3] == "hubs" && parts[5] == "devices" && numericId(parts[2]) &&
                   hexId(parts[4]) && numericId(parts[6])) {
            recordLocation(parts[2], parts[4], parts[6], data)
        }
    } catch (Exception e) {
        log.warn "PetHubLocal message processing failed (" + e.class.simpleName + ")"
    }
}

private String flapMode(Object value) {
    return [3: "keep in", 4: "locked", 5: "keep out", 6: "unlocked"][value] ?: "unknown"
}

private String doorDni(String hub, String door) { "PHLD-" + integrationId() + "-" + hub + "-" + door }

private def ensureDoor(String hub, String door, String name) {
    String dni = doorDni(hub, door)
    def child = getChildDevice(dni)
    if (!child) {
        child = addChildDevice("local.pethublocal", "PetHubLocal Cat Flap", dni, [label: name, isComponent: true])
        child.updateDataValue("autoLabel", name)
        updatePet(child, [mqttStatus: device?.currentValue("mqttStatus") ?: "unknown"])
    } else {
        String old = child.getDataValue("autoLabel")
        if (old && child.label == old && name != old) child.setLabel(name)
        child.updateDataValue("autoLabel", name)
    }
    return child
}

private boolean validTime(String value) {
    value != null && value ==~ /(?:[01][0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9])?/
}

def requestCurfew(String dni, String period, String enabled, String start, String end) {
    List parts = dni?.tokenize("-") ?: []
    if (parts.size() != 4 || parts[0] != "PHLD" || parts[1] != integrationId() ||
        !hexId(parts[2]) || !numericId(parts[3]) || !(period in ["1", "2", "3", "4"]) ||
        !(enabled in ["on", "off"]) || !validTime(start) || !validTime(end)) return
    def child = getChildDevice(dni)
    Map door = state.doors?.get(doorKey(parts[2], parts[3])) as Map
    if (!child || !door || state.hubs?.get(parts[2]) != true ||
        device.currentValue("mqttStatus") != "connected" || child.currentValue("syncStatus") == "awaiting flap") return
    if (start.length() == 5) start += ":00"
    if (end.length() == 5) end += ":00"
    String prefix = "curfew" + period
    Map expected = [(prefix + "Enabled"): enabled, (prefix + "Start"): start, (prefix + "End"): end]
    if (expected.every { key, value -> child.currentValue(key) == value }) return
    child.markPending(JsonOutput.toJson([values: expected]))
    try {
        publishFlapCommand(door.mac.toString(), "start", period, start)
        publishFlapCommand(door.mac.toString(), "end", period, end)
        publishFlapCommand(door.mac.toString(), "enabled", period, enabled)
    } catch (Exception ignored) {
        child.failPending()
    }
}

def requestFlapCommand(String dni, String action, String slot, String value) {
    List parts = dni?.tokenize("-") ?: []
    if (parts.size() != 4 || parts[0] != "PHLD" || parts[1] != integrationId().toString() ||
        !hexId(parts[2]) || !numericId(parts[3])) return
    def child = getChildDevice(dni)
    Map door = state.doors?.get(doorKey(parts[2], parts[3])) as Map
    if (!child || !door || state.hubs?.get(parts[2]) != true) {
        if (child) updatePet(child, [syncStatus: "hub offline"])
        return
    }
    if (child.currentValue("syncStatus") == "awaiting flap") return
    String attribute
    if (action == "mode" && value in ["unlocked", "keep in", "keep out", "locked"]) {
        attribute = "flapMode"
        slot = "1"
    } else if (slot in ["1", "2", "3", "4"] && action == "enabled" && value in ["on", "off"]) {
        attribute = "curfew" + slot + "Enabled"
    } else if (slot in ["1", "2", "3", "4"] && action in ["start", "end"] && validTime(value)) {
        if (value.length() == 5) value += ":00"
        attribute = "curfew" + slot + (action == "start" ? "Start" : "End")
    } else return
    if (child.currentValue(attribute) == value) return
    child.markPending(JsonOutput.toJson([attribute: attribute, value: value]))
    try {
        publishFlapCommand(door.mac.toString(), action, slot, value)
    } catch (Exception e) {
        child.failPending()
    }
}

// Reuse one existing per-door device when upgrading. Additional legacy devices
// are retained for manual automation migration and are never chosen for commands.
private String petIdForDni(String dni) {
    List parts = dni?.tokenize("-") ?: []
    if (parts.size() == 3 && parts[0] == "PHLP" && parts[1] == integrationId().toString() && numericId(parts[2])) return parts[2]
    if (parts.size() == 5 && parts[0] == "PHL" && parts[1] == integrationId().toString() &&
        hexId(parts[2]) && numericId(parts[3]) && numericId(parts[4])) return parts[4]
    return null
}

private def petChild(String pet) {
    def canonical = getChildDevice(petDni(pet))
    if (canonical) return canonical
    return getChildDevices().findAll { petIdForDni(it.deviceNetworkId) == pet }
        .sort { it.deviceNetworkId }.find { true }
}

private def ensurePet(String pet) {
    def child = petChild(pet)
    if (!child) {
        String label = state.petNames?.get(pet) ?: ("Pet " + pet)
        child = addChildDevice("local.pethublocal", "PetHubLocal Pet", petDni(pet), [label: label, isComponent: true])
        child.updateDataValue("autoLabel", label)
        updatePet(child, [mqttStatus: device?.currentValue("mqttStatus") ?: "unknown"])
    }
    getChildDevices().findAll { petIdForDni(it.deviceNetworkId) == pet && it.deviceNetworkId != child.deviceNetworkId }.each {
        if (it.currentValue("syncStatus") != "legacy duplicate - migrate automations") {
            updatePet(it, [syncStatus: "legacy duplicate - migrate automations"])
        }
    }
    return child
}

private void refreshLabels() {
    Set pets = getChildDevices().collect { petIdForDni(it.deviceNetworkId) }.findAll { it != null } as Set
    pets.each { pet ->
        def child = petChild(pet.toString())
        String label = state.petNames?.get(pet) ?: ("Pet " + pet)
        String old = child.getDataValue("autoLabel")
        if (old && child.label == old && label != old) child.setLabel(label)
        child.updateDataValue("autoLabel", label)
        Map location = state.locations?.get(pet) as Map
        String doorName = location ? state.doors?.get(doorKey(location.hub.toString(), location.door.toString()))?.name : null
        if (doorName) updatePet(child, [lastDoor: doorName])
    }
    (state.doors ?: [:]).each { key, door ->
        List parts = key.tokenize("-")
        def flap = getChildDevice(doorDni(parts[0], parts[1]))
        if (flap) updatePet(flap, [registeredPets: registeredPetsJson(door.slots as Map)])
    }
}

private String doorPetAccessJson(Map slots) {
    return JsonOutput.toJson(new TreeMap(slots ?: [:]))
}

private String registeredPetsJson(Map slots) {
    return JsonOutput.toJson((slots ?: [:]).keySet().sort().collect { pet ->
        [id: pet, name: state.petNames?.get(pet) ?: ("Pet " + pet), mode: slots[pet]]
    })
}

private Map assignedDoors(String pet) {
    return (state.doors ?: [:]).findAll { key, door -> door.slots?.containsKey(pet) } as Map
}

private void refreshPetAccess(String pet) {
    def child = petChild(pet)
    if (!child) return
    Map doors = assignedDoors(pet)
    Set modes = doors.values().collect { it.slots[pet] } as Set
    String mode = !modes || modes.contains("unknown") ? "unknown" : modes.size() == 1 ? modes.first() : "mixed"
    int online = doors.keySet().count { key -> state.hubs?.get(key.tokenize("-")[0]) == true }
    String hubStatus = !doors ? "unknown" : online == doors.size() ? "online" : online == 0 ? "offline" : "partial"
    boolean pending = doors.values().any { it.requests?.containsKey(pet) }
    Map update = [accessMode: mode, hubStatus: hubStatus]
    if (pending) update.syncStatus = "awaiting flap"
    updatePet(child, update)
}

private void refreshAllPets() {
    Set pets = getChildDevices().collect { petIdForDni(it.deviceNetworkId) }.findAll { it != null } as Set
    pets.each { refreshPetAccess(it.toString()) }
}

private Long actionTimestamp(Object value) {
    try { return value == null ? null : value.toString().toLong() } catch (Exception ignored) { return null }
}

private void recordLocation(String pet, String hub, String door, Map data) {
    Map locations = (state.locations ?: [:]) as Map
    Map previous = locations[pet] as Map
    Long incomingTime = actionTimestamp(data.last_action_timestamp)
    Long previousTime = actionTimestamp(previous?.timestamp)
    if (previousTime != null && (incomingTime == null || incomingTime <= previousTime)) return
    if (!(data.location in [0, 1])) return
    Map location = [location: data.location, timestamp: incomingTime, hub: hub, door: door]
    locations[pet] = location
    state.locations = locations
    def child = ensurePet(pet)
    String doorName = state.doors?.get(doorKey(hub, door))?.name ?: ("Flap " + door)
    Map update = [presence: data.location == 0 ? "present" : "not present",
        locationState: data.location == 0 ? "inside" : "outside", lastDoor: doorName]
    if (incomingTime != null) update.lastActivity = incomingTime.toString()
    updatePet(child, update)
}

private void updatePet(def child, Map update) { child.applyPetState(JsonOutput.toJson(update)) }

private boolean canSetDoorPet(String key, Map door, String pet) {
    String hub = key.tokenize("-")[0]
    def flap = getChildDevice(doorDni(hub, key.tokenize("-")[1]))
    return flap != null && door.slots?.containsKey(pet) && state.hubs?.get(hub) == true &&
        flap.currentValue("syncStatus") != "awaiting flap" &&
        device?.currentValue("mqttStatus") == "connected"
}

private boolean sendDoorPetAccess(String key, Map door, String pet, boolean enabled) {
    String hub = key.tokenize("-")[0], doorId = key.tokenize("-")[1]
    def flap = getChildDevice(doorDni(hub, doorId))
    Map expected = new LinkedHashMap(door.slots as Map)
    expected[pet] = enabled ? "indoor only" : "normal"
    flap.markPending(JsonOutput.toJson([attribute: "petAccess", value: doorPetAccessJson(expected)]))
    try {
        publishInsideOnly(door.mac.toString(), pet, enabled.toString())
        return true
    } catch (Exception ignored) {
        flap.failPending()
        return false
    }
}

def requestDoorPetAccess(String dni, String pet, String mode) {
    List parts = dni?.tokenize("-") ?: []
    if (parts.size() != 4 || parts[0] != "PHLD" || parts[1] != integrationId().toString() ||
        !hexId(parts[2]) || !numericId(parts[3]) || !numericId(pet) || !(mode in ["normal", "indoor only"])) return
    String key = doorKey(parts[2], parts[3])
    Map door = state.doors?.get(key) as Map
    def flap = getChildDevice(dni)
    if (!door || !canSetDoorPet(key, door, pet)) {
        if (flap) updatePet(flap, [syncStatus: "hub offline, busy or tag unassigned"])
        return
    }
    if ((door.requests?.get(pet) ?: door.slots[pet]) == mode) return
    sendDoorPetAccess(key, door, pet, mode == "indoor only")
}

def requestIndoorOnly(String dni, boolean enabled) {
    String pet = petIdForDni(dni)
    if (!pet) return
    def child = petChild(pet)
    if (!child || child.deviceNetworkId != dni) return
    Map doors = assignedDoors(pet)
    String mode = enabled ? "indoor only" : "normal"
    if (!doors || doors.any { key, door -> !canSetDoorPet(key, door as Map, pet) }) {
        updatePet(child, [syncStatus: "hub offline, busy or tag unassigned"])
        return
    }
    Map changes = doors.findAll { key, door -> (door.requests?.get(pet) ?: door.slots[pet]) != mode } as Map
    if (!changes) return
    child.markPending(enabled ? "on" : "off")
    boolean ok = true
    changes.each { key, door ->
        if (!sendDoorPetAccess(key.toString(), door as Map, pet, enabled)) ok = false
    }
    if (!ok) child.failPending()
}

def bridgeStatus(String status) {
    if (status != "connected") state.hubs = [:]
    getChildDevices().findAll { it.deviceNetworkId != bridgeDni() }.each {
        updatePet(it, [mqttStatus: status])
    }
}
