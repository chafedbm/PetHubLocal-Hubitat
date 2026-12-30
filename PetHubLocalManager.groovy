import groovy.json.JsonOutput
import groovy.json.JsonSlurper

definition(name: "PetHubLocal Manager", namespace: "local.pethublocal", author: "OpenAI",
    description: "Discovers cat flaps and pets and manages one MQTT connection.",
    category: "Convenience", version: appVer(), installOnOpen: true)

String appVer() { "3.2.0" }

preferences {
    page(name: "mainPage")
}

def mainPage() {
    def bridge = getChildDevice(bridgeDni())
    String rawStatus = bridge?.currentValue("mqttStatus") ?: "not connected"
    def deadline = bridge?.currentValue("connectionDeadline")
    boolean testing = state.showTestStatus == true && state.testStarted != null
    String testStatus = testing ? testResultFor(bridge?.currentValue("connectionTestResult"), state.testId?.toString()) : null
    // Return to the settings page for every terminal result, including errors.
    if (testing) {
        String outcome = testStatus ?: (now() - (state.testStarted as Long) >= 12000L ? "connection timed out" : null)
        if (outcome && outcome != "connecting") {
            state.lastTestStatus = outcome
            state.remove("showTestStatus")
            testing = false
        }
    }
    Map pageOptions = [name: "mainPage", title: "PetHubLocal Manager", install: true, uninstall: true]
    if (testing) pageOptions.refreshInterval = 3
    dynamicPage(pageOptions) {
        if (testing) {
            section("MQTT connection test") {
                paragraph mqttStatusDisplay("connecting")
            }
        } else {
            section("MQTT broker") {
                input "broker", "text", title: "Broker URL (for example tcp://192.168.1.10:1883)", required: true
                input "mqttUser", "text", title: "Username", required: true
                input "mqttPassword", "password", title: "Password", required: true
                input "topicBase", "text", title: "PetHubLocal base topic", defaultValue: "PetHubLocal", required: true
                input "hubUrl", "text", title: "PetHubLocal URL for flap settings",
                    defaultValue: "http://pethub.local", required: false
                input "testMqtt", "button", title: "Save & test connection"
            }
            section("Discovery") {
                paragraph "The app creates one device per pet and one per cat flap. No manual device creation is needed."
                if (state.lastTestStatus && state.lastTestStatus != rawStatus) {
                    paragraph "Last connection test — " + mqttStatusDisplay(state.lastTestStatus)
                } else {
                    paragraph mqttStatusDisplay(state.lastTestStatus ?: effectiveMqttStatus(rawStatus, deadline))
                }
            }
        }
    }
}

private String testResultFor(Object value, String id) {
    if (!value || !id) return null
    try {
        Map result = new JsonSlurper().parseText(value.toString()) as Map
        return result.id?.toString() == id ? result.status?.toString() : null
    } catch (Exception ignored) { return null }
}

private String effectiveMqttStatus(String status, Object deadline) {
    if (status == "connecting" && deadline && now() >= (deadline as Long)) return "connection timed out"
    return status
}

def appButtonHandler(String buttonName) {
    if (buttonName == "testMqtt") {
        state.remove("lastTestStatus")
        state.showTestStatus = true
        state.testStarted = now()
        state.testSequence = ((state.testSequence ?: 0) as Long) + 1L
        state.testId = state.testStarted.toString() + "-" + state.testSequence.toString()
        // Hubitat saves submitted inputs after the button handler returns.
        runIn(2, "testMqttConnection", [overwrite: true])
    } else if (buttonName == "editMqttSettings") {
        state.remove("showTestStatus")
    }
}

def testMqttConnection() {
    if (state.testId) ensureBridge().connectBrokerForTest(state.testId.toString())
}

private String mqttStatusDisplay(String status) {
    Map colors = ["connected": "#16803c", "connecting": "#ad7000",
        "authentication rejected": "#dc3545", "connection failed": "#dc3545", "invalid broker URL": "#dc3545",
        "connection timed out": "#dc3545",
        "subscription failed": "#dc3545", "disconnected": "#dc3545"]
    String color = colors[status] ?: "#777777"
    String label = colors.containsKey(status) || status in ["not connected", "configuration required"] ? status : "unknown"
    String hint = status == "authentication rejected" ? " Check the broker username, password and account permissions." :
        status == "connection failed" ? " Check the broker address, port and network connection." :
        status == "connection timed out" ? " No connection within 5 seconds. Check the broker address, port and network." :
        status == "invalid broker URL" ? " Enter tcp://host:port, for example tcp://192.168.1.100:1883." : ""
    return "MQTT status: <span style='color:${color};font-weight:bold'>${label}</span>${hint}"
}

def installed() { initialize() }
def updated() {
    state.remove("showTestStatus")
    initialize()
}
def uninstalled() {
    try { getChildDevice(bridgeDni())?.disconnectBroker() } catch (Exception ignored) { }
}

private String bridgeDni() { "PHL-" + app.id + "-bridge" }
private String baseTopic() { (topicBase ?: "PetHubLocal").toString().replaceAll('/+$', '') }
private String doorKey(String hub, String door) { hub + "-" + door }
private String petDni(String pet) { "PHLP-" + app.id + "-" + pet }
private boolean hexId(Object value) { value != null && value.toString() ==~ /[0-9A-F]{16}/ }
private boolean numericId(Object value) { value != null && value.toString() ==~ /[0-9]+/ }

def initialize() {
    ["doors", "hubs", "locations", "petNames"].each { state.remove(it) }
    ensureBridge().connectBroker()
}

private def ensureBridge() {
    def bridge = getChildDevice(bridgeDni())
    if (!bridge) {
        bridge = addChildDevice("local.pethublocal", "PetHubLocal MQTT Bridge", bridgeDni(),
            [label: "PetHubLocal MQTT Bridge", isComponent: false])
    }
    return bridge
}

// Called only by the bridge driver. Credentials remain in the app settings.
def brokerConfig() {
    String base = baseTopic()
    if (!(base ==~ /[A-Za-z0-9_\/-]+/) || base.contains("//")) throw new IllegalArgumentException("Invalid topic base")
    return [base: base, url: broker?.toString(), user: mqttUser?.toString(), password: mqttPassword?.toString(),
        topics: [base + "/config/devices/+/+/config", base + "/config/pets/+/config",
                 base + "/config/pets/+/hubs/+/devices/+", base + "/ha/hub/+/LWT"]]
}

def receiveMqtt(String topic, String payload) {
    String prefix = baseTopic() + "/"
    if (!topic?.startsWith(prefix)) return
    List parts = topic.substring(prefix.length()).tokenize("/")
    try {
        if (parts.size() == 4 && parts[0] == "ha" && parts[1] == "hub" && parts[3] == "LWT" && hexId(parts[2])) {
            Map hubs = (state.hubs ?: [:]) as Map
            hubs[parts[2]] = payload == "online"
            state.hubs = hubs
            getChildDevices().findAll { it.deviceNetworkId.startsWith("PHLD-" + app.id + "-" + parts[2] + "-") }.each {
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
            (data.tag_slots ?: []).findAll { it.confirmed == true && numericId(it.pet_id) }.each {
                slots[it.pet_id.toString()] = it.lock_state == 3 ? "indoor only" : it.lock_state == 2 ? "normal" : "unknown"
            }
            Map doors = (state.doors ?: [:]) as Map
            Map oldSlots = (doors[doorKey(hub, door)]?.slots ?: [:]) as Map
            doors[doorKey(hub, door)] = [mac: mac, name: data.name?.toString() ?: ("Flap " + door),
                mode: flapMode(data.lock_state), slots: slots]
            state.doors = doors
            def flap = ensureDoor(hub, door, doors[doorKey(hub, door)].name)
            Map flapUpdate = [flapMode: flapMode(data.lock_state),
                hubStatus: state.hubs?.get(hub) == true ? "online" : "unknown",
                petAccess: doorPetAccessJson(slots)]
            def modes = data.device_config?.custom_modes
            if (modes == null) modes = data.custom_modes
            if (modes instanceof Number && modes >= 0) {
                flapUpdate.putAll(customModeState(modes as Integer))
            }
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

private String doorDni(String hub, String door) { "PHLD-" + app.id + "-" + hub + "-" + door }

private def ensureDoor(String hub, String door, String name) {
    String dni = doorDni(hub, door)
    def child = getChildDevice(dni)
    if (!child) {
        child = addChildDevice("local.pethublocal", "PetHubLocal Cat Flap", dni, [label: name, isComponent: false])
        child.updateDataValue("autoLabel", name)
        updatePet(child, [mqttStatus: getChildDevice(bridgeDni())?.currentValue("mqttStatus") ?: "unknown"])
    } else {
        String old = child.getDataValue("autoLabel")
        if (old && child.label == old && name != old) child.setLabel(name)
        child.updateDataValue("autoLabel", name)
    }
    return child
}

private Map customModeBits() {
    return [doubleTag: 1, extendedRange: 2, nonSelectiveExit: 4, metalMode: 8, fastLocking: 16]
}

private Map customModeState(Integer bits) {
    Map result = [customModes: bits.toString()]
    customModeBits().each { key, bit -> result[key] = (bits & bit) ? "on" : "off" }
    return result
}

def requestFlapCustomMode(String dni, String mode, String enabled) {
    List parts = dni?.tokenize("-") ?: []
    if (parts.size() != 4 || parts[0] != "PHLD" || parts[1] != app.id.toString() ||
        !hexId(parts[2]) || !numericId(parts[3]) || !(enabled in ["on", "off"])) return
    Integer bit = customModeBits()[mode] as Integer
    def child = getChildDevice(dni)
    Map door = state.doors?.get(doorKey(parts[2], parts[3])) as Map
    if (!bit || !child || !door || child.currentValue("syncStatus") == "awaiting flap") return
    String base = (hubUrl ?: "http://pethub.local").toString().replaceAll('/+$', '')
    try {
        URI uri = new URI(base)
        if (uri.scheme != "http" || !uri.host || uri.userInfo || uri.query || uri.fragment || uri.path) {
            throw new IllegalArgumentException("Invalid hub URL")
        }
        Map current
        httpGet([uri: base + "/devices", contentType: "application/json", timeout: 15]) { response ->
            def matches = (response.data?.devices ?: []).findAll {
                it.device_id?.toString() == parts[3] && it.type == "Cat Flap" &&
                it.mac?.toString()?.replaceAll(":", "")?.toUpperCase() == door.mac
            }
            if (matches.size() != 1) throw new IllegalStateException("Flap not found on configured hub")
            current = matches[0] as Map
        }
        if (!(current?.config?.custom_modes instanceof Number)) throw new IllegalStateException("Missing custom modes")
        Integer oldBits = current.config.custom_modes as Integer
        Integer newBits = enabled == "on" ? (oldBits | bit) : (oldBits & ~bit)
        if (newBits == oldBits) return
        child.markPending(JsonOutput.toJson([attribute: "customModes", value: newBits.toString()]))
        httpPost([uri: base + "/device/edit", contentType: "application/json",
                  requestContentType: "application/json", timeout: 15,
                  body: [device_id: current.device_id, name: current.name, type: 6,
                         config: [custom_modes: newBits]]]) { response ->
            if (response.data?.error) throw new IllegalStateException("Hub rejected custom modes")
        }
    } catch (Exception e) {
        child.failPending()
        log.warn "PetHubLocal custom mode change failed (" + e.class.simpleName + ")"
    }
}

private boolean validTime(String value) {
    value != null && value ==~ /(?:[01][0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9])?/
}

def requestFlapCommand(String dni, String action, String slot, String value) {
    List parts = dni?.tokenize("-") ?: []
    if (parts.size() != 4 || parts[0] != "PHLD" || parts[1] != app.id.toString() ||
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
        getChildDevice(bridgeDni()).publishFlapCommand(door.mac.toString(), action, slot, value)
    } catch (Exception e) {
        child.failPending()
    }
}

// Reuse one existing per-door device when upgrading. Additional legacy devices
// are retained for manual automation migration and are never chosen for commands.
private String petIdForDni(String dni) {
    List parts = dni?.tokenize("-") ?: []
    if (parts.size() == 3 && parts[0] == "PHLP" && parts[1] == app.id.toString() && numericId(parts[2])) return parts[2]
    if (parts.size() == 5 && parts[0] == "PHL" && parts[1] == app.id.toString() &&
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
        child = addChildDevice("local.pethublocal", "PetHubLocal Pet", petDni(pet), [label: label, isComponent: false])
        child.updateDataValue("autoLabel", label)
        updatePet(child, [mqttStatus: getChildDevice(bridgeDni())?.currentValue("mqttStatus") ?: "unknown"])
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
    updatePet(child, [accessMode: mode, hubStatus: hubStatus])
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
        getChildDevice(bridgeDni())?.currentValue("mqttStatus") == "connected"
}

private boolean sendDoorPetAccess(String key, Map door, String pet, boolean enabled) {
    String hub = key.tokenize("-")[0], doorId = key.tokenize("-")[1]
    def flap = getChildDevice(doorDni(hub, doorId))
    Map expected = new LinkedHashMap(door.slots as Map)
    expected[pet] = enabled ? "indoor only" : "normal"
    flap.markPending(JsonOutput.toJson([attribute: "petAccess", value: doorPetAccessJson(expected)]))
    try {
        getChildDevice(bridgeDni()).publishInsideOnly(door.mac.toString(), pet, enabled.toString())
        return true
    } catch (Exception ignored) {
        flap.failPending()
        return false
    }
}

def requestDoorPetAccess(String dni, String pet, String mode) {
    List parts = dni?.tokenize("-") ?: []
    if (parts.size() != 4 || parts[0] != "PHLD" || parts[1] != app.id.toString() ||
        !hexId(parts[2]) || !numericId(parts[3]) || !numericId(pet) || !(mode in ["normal", "indoor only"])) return
    String key = doorKey(parts[2], parts[3])
    Map door = state.doors?.get(key) as Map
    def flap = getChildDevice(dni)
    if (!door || !canSetDoorPet(key, door, pet)) {
        if (flap) updatePet(flap, [syncStatus: "hub offline, busy or tag unassigned"])
        return
    }
    if (door.slots[pet] == mode) return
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
    Map changes = doors.findAll { key, door -> door.slots[pet] != mode } as Map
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
