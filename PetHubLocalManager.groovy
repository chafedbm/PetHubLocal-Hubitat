import groovy.json.JsonOutput
import groovy.json.JsonSlurper

definition(name: "PetHubLocal Manager", namespace: "local.pethublocal", author: "OpenAI",
    description: "Discovers cat flaps and pets and manages one MQTT connection.",
    category: "Convenience", version: appVer())

String appVer() { "2.1.8" }

preferences {
    page(name: "mainPage")
}

def mainPage() {
    def bridge = getChildDevice(bridgeDni())
    String rawStatus = bridge?.currentValue("mqttStatus") ?: "not connected"
    def deadline = bridge?.currentValue("connectionDeadline")
    boolean testing = state.showTestStatus == true && state.testStarted != null
    if (testing && now() - (state.testStarted as Long) >= 3000L && rawStatus == "connected") {
        state.remove("showTestStatus")
        testing = false
    }
    Map pageOptions = [name: "mainPage", title: "PetHubLocal Manager", install: true, uninstall: true]
    if (testing) pageOptions.refreshInterval = 3
    dynamicPage(pageOptions) {
        if (testing) {
            section("MQTT connection test") {
                // The bridge can block in connect(); app state may not be saved until it returns.
                // Read the bridge directly after the short scheduling delay.
                boolean starting = now() - (state.testStarted as Long) < 3000L
                String status = starting ? "connecting" : effectiveMqttStatus(rawStatus, deadline)
                paragraph mqttStatusDisplay(status)
                input "editMqttSettings", "button", title: "Edit broker settings"
            }
        } else {
            section("MQTT broker") {
                input "broker", "text", title: "Broker URL (for example tcp://192.168.1.10:1883)", required: true
                input "mqttUser", "text", title: "Username", required: true
                input "mqttPassword", "password", title: "Password", required: true
                input "topicBase", "text", title: "PetHubLocal base topic", defaultValue: "PetHubLocal", required: true
                if (bridge) {
                    input "testMqtt", "button", title: "Save & test connection"
                } else {
                    paragraph "Select Done to install the app, then reopen it to test the connection."
                }
            }
            section("Discovery") {
                paragraph "The app creates a device for each registered pet on each cat flap. No manual device creation is needed."
                paragraph mqttStatusDisplay(effectiveMqttStatus(rawStatus, deadline))
            }
        }
    }
}

private String effectiveMqttStatus(String status, Object deadline) {
    if (status == "connecting" && deadline && now() >= (deadline as Long)) return "connection timed out"
    return status
}

def appButtonHandler(String buttonName) {
    if (buttonName == "testMqtt") {
        state.showTestStatus = true
        state.testStarted = now()
        // Hubitat saves submitted inputs after the button handler returns.
        runIn(2, "testMqttConnection", [overwrite: true])
    } else if (buttonName == "editMqttSettings") {
        state.remove("showTestStatus")
    }
}

def testMqttConnection() {
    getChildDevice(bridgeDni())?.connectBroker()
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
        status == "connection timed out" ? " No connection within 10 seconds. Check the broker address, port and network." :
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
private String petDni(String hub, String door, String pet) { "PHL-" + app.id + "-" + hub + "-" + door + "-" + pet }
private boolean hexId(Object value) { value != null && value.toString() ==~ /[0-9A-F]{16}/ }
private boolean numericId(Object value) { value != null && value.toString() ==~ /[0-9]+/ }

def initialize() {
    ["doors", "hubs", "locations", "petNames"].each { state.remove(it) }
    def bridge = getChildDevice(bridgeDni())
    if (!bridge) {
        bridge = addChildDevice("local.pethublocal", "PetHubLocal MQTT Bridge", bridgeDni(),
            [label: "PetHubLocal MQTT Bridge", isComponent: false])
    }
    bridge.connectBroker()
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
            getChildDevices().findAll { it.deviceNetworkId.startsWith("PHL-" + app.id + "-" + parts[2] + "-") }.each {
                updatePet(it, [hubStatus: payload == "online" ? "online" : "offline"])
            }
            getChildDevices().findAll { it.deviceNetworkId.startsWith("PHLD-" + app.id + "-" + parts[2] + "-") }.each {
                updatePet(it, [hubStatus: payload == "online" ? "online" : "offline"])
            }
            return
        }
        Map data = new JsonSlurper().parseText(payload) as Map
        if (parts.size() == 4 && parts[0] == "config" && parts[1] == "pets" && parts[3] == "config" && numericId(parts[2])) {
            Map names = (state.petNames ?: [:]) as Map
            names[parts[2]] = data.name?.toString() ?: ("Pet " + parts[2])
            state.petNames = names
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
            doors[doorKey(hub, door)] = [mac: mac, name: data.name?.toString() ?: ("Flap " + door),
                mode: flapMode(data.lock_state), slots: slots]
            state.doors = doors
            def flap = ensureDoor(hub, door, doors[doorKey(hub, door)].name)
            Map flapUpdate = [flapMode: flapMode(data.lock_state),
                hubStatus: state.hubs?.get(hub) == true ? "online" : "unknown"]
            (data.device_config?.curfews ?: []).take(4).eachWithIndex { curfew, index ->
                String key = "curfew" + (index + 1)
                flapUpdate[key + "Enabled"] = curfew.enabled == true ? "on" : "off"
                flapUpdate[key + "Start"] = String.format("%02d:%02d:00", curfew.start_hour ?: 0, curfew.start_minute ?: 0)
                flapUpdate[key + "End"] = String.format("%02d:%02d:00", curfew.end_hour ?: 0, curfew.end_minute ?: 0)
            }
            updatePet(flap, flapUpdate)
            slots.each { pet, mode ->
                def child = ensurePet(hub, door, pet.toString())
                updatePet(child, [accessMode: mode, flapMode: flapMode(data.lock_state),
                    hubStatus: state.hubs?.get(hub) == true ? "online" : "unknown"])
            }
            getChildDevices().findAll { it.deviceNetworkId.startsWith("PHL-" + app.id + "-" + hub + "-" + door + "-") }.each {
                String pet = it.deviceNetworkId.tokenize("-").last()
                if (!slots.containsKey(pet)) updatePet(it, [accessMode: "unknown", syncStatus: "tag no longer assigned"])
            }
            refreshLabels()
        } else if (parts.size() == 7 && parts[0] == "config" && parts[1] == "pets" &&
                   parts[3] == "hubs" && parts[5] == "devices" && numericId(parts[2]) &&
                   hexId(parts[4]) && numericId(parts[6])) {
            String key = petDni(parts[4], parts[6], parts[2])
            Map locations = (state.locations ?: [:]) as Map
            Map location = [location: data.location, timestamp: data.last_action_timestamp]
            locations[key] = location
            state.locations = locations
            def child = getChildDevice(key)
            if (child) updateLocation(child, location)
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

private def ensurePet(String hub, String door, String pet) {
    String dni = petDni(hub, door, pet)
    def child = getChildDevice(dni)
    if (!child) {
        String label = petLabel(hub, door, pet)
        child = addChildDevice("local.pethublocal", "PetHubLocal Pet", dni, [label: label, isComponent: false])
        child.updateDataValue("autoLabel", label)
        updatePet(child, [mqttStatus: getChildDevice(bridgeDni())?.currentValue("mqttStatus") ?: "unknown"])
        if (state.locations?.get(dni)) updateLocation(child, state.locations[dni])
    }
    return child
}

private String petLabel(String hub, String door, String pet) {
    return (state.petNames?.get(pet) ?: ("Pet " + pet)) + " - " +
        (state.doors?.get(doorKey(hub, door))?.name ?: ("Flap " + door))
}

private void refreshLabels() {
    getChildDevices().findAll { it.deviceNetworkId != bridgeDni() }.each { child ->
        List parts = child.deviceNetworkId.tokenize("-")
        if (parts.size() == 5 && parts[0] == "PHL" && parts[1] == app.id.toString()) {
            String label = petLabel(parts[2], parts[3], parts[4])
            String old = child.getDataValue("autoLabel")
            if (old && child.label == old && label != old) child.setLabel(label)
            child.updateDataValue("autoLabel", label)
        }
    }
}

private void updateLocation(def child, Map location) {
    Map update = [:]
    if (location.location == 0) { update.presence = "present"; update.locationState = "inside" }
    else if (location.location == 1) { update.presence = "not present"; update.locationState = "outside" }
    else update.locationState = "unknown"
    if (location.timestamp) update.lastActivity = location.timestamp.toString()
    updatePet(child, update)
}

private void updatePet(def child, Map update) { child.applyPetState(JsonOutput.toJson(update)) }

def requestIndoorOnly(String dni, boolean enabled) {
    List parts = dni?.tokenize("-") ?: []
    if (parts.size() != 5 || parts[0] != "PHL" || parts[1] != app.id.toString() ||
        !hexId(parts[2]) || !numericId(parts[3]) || !numericId(parts[4])) return
    def child = getChildDevice(dni)
    Map door = state.doors?.get(doorKey(parts[2], parts[3])) as Map
    if (!child || !door?.slots?.containsKey(parts[4]) || state.hubs?.get(parts[2]) != true) {
        if (child) updatePet(child, [syncStatus: "hub offline or tag unassigned"])
        return
    }
    if (child.currentValue("syncStatus") == "awaiting flap") return
    if (child.currentValue("accessMode") == (enabled ? "indoor only" : "normal")) return
    child.markPending(enabled ? "on" : "off")
    try {
        getChildDevice(bridgeDni()).publishInsideOnly(door.mac.toString(), parts[4], enabled.toString())
    } catch (Exception e) {
        child.failPending()
    }
}

def bridgeStatus(String status) {
    if (status != "connected") state.hubs = [:]
    getChildDevices().findAll { it.deviceNetworkId != bridgeDni() }.each {
        updatePet(it, [mqttStatus: status])
    }
}
