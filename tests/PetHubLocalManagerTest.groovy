import groovy.json.JsonOutput
import groovy.json.JsonSlurper

class TestChild {
    String deviceNetworkId
    String label
    Map values = [:]
    Map data = [:]
    List commands = []
    Map pending = [:]
    void updateDataValue(String key, String value) { data[key] = value }
    String getDataValue(String key) { data[key] }
    void setLabel(String value) { label = value }
    Object currentValue(String key) { values[key] }
    void applyPetState(String json) {
        Map update = new JsonSlurper().parseText(json) as Map
        values.putAll(update)
        if (pending && update[pending.attribute] == pending.value) {
            pending = [:]
            values.syncStatus = "state reported"
        }
    }
    void markPending(String desired) {
        pending = desired.startsWith("{") ? new JsonSlurper().parseText(desired) as Map :
            [attribute: "accessMode", value: desired == "on" ? "indoor only" : "normal"]
        values.syncStatus = "awaiting flap"
    }
    void failPending() { values.syncStatus = "command failed" }
    void connectBroker() { values.mqttStatus = "connected" }
    void connectBrokerForTest(String id) { values.lastTestId = id }
    void publishInsideOnly(String mac, String pet, String enabled) { commands << [mac, pet, enabled] }
    void publishFlapCommand(String mac, String action, String slot, String value) { commands << [mac, action, slot, value] }
}

def children = [:]
def warnings = []
def stateMap = [:]
def scheduled = []
def rendered = [inputs: [], paragraphs: []]
def clock = [time: 123456L]
def binding = new Binding([
    definition: { Map ignored -> }, preferences: { Closure ignored -> },
    app: [id: 42], state: stateMap, topicBase: "PetHubLocal",
    now: { -> clock.time }, runIn: { int delay, String method, Map options -> scheduled << [delay, method, options] },
    dynamicPage: { Map options, Closure body -> rendered.options = options; body.call() },
    section: { String title, Closure body -> body.call() },
    input: { Object... args -> rendered.inputs << args.toList() },
    paragraph: { String value -> rendered.paragraphs << value },
    broker: "tcp://blueiris:1883", mqttUser: "test", mqttPassword: "test",
    log: [warn: { String message -> warnings << message }],
    getChildDevice: { String id -> children[id] },
    getChildDevices: { -> children.values().toList() },
    addChildDevice: { String ns, String type, String id, Map options ->
        def child = new TestChild(deviceNetworkId: id, label: options.label)
        children[id] = child
        child
    }
])
def manager = new GroovyShell(binding).parse(new File("Hubitat/PetHubLocal/PetHubLocalManager.groovy"))
manager.run()
manager.mainPage()
assert rendered.inputs.any { it.contains("testMqtt") }
assert children.isEmpty()
rendered.inputs.clear()
rendered.paragraphs.clear()
manager.initialize()
manager.appButtonHandler("testMqtt")
assert scheduled == [[2, "testMqttConnection", [overwrite: true]]]
manager.mainPage()
assert rendered.options.refreshInterval == 3
assert !rendered.inputs.toString().contains("Broker URL")
clock.time += 25000L
children["PHL-42-bridge"].values.mqttStatus = "authentication rejected"
children["PHL-42-bridge"].values.connectionTestResult = JsonOutput.toJson([id: "old", status: "connection timed out"])
rendered.paragraphs.clear()
rendered.inputs.clear()
manager.mainPage()
assert !rendered.paragraphs.any { it.contains("authentication rejected") }
assert rendered.inputs.toString().contains("Broker URL")
assert rendered.paragraphs.any { it.contains("connection timed out") }
assert !rendered.options.containsKey("refreshInterval")

manager.appButtonHandler("testMqtt")
children["PHL-42-bridge"].values.connectionTestResult = JsonOutput.toJson([id: stateMap.testId, status: "authentication rejected"])
rendered.paragraphs.clear()
rendered.inputs.clear()
manager.mainPage()
assert !rendered.options.containsKey("refreshInterval")
assert rendered.inputs.toString().contains("Broker URL")
assert rendered.paragraphs.any { it.contains("authentication rejected") }
assert !stateMap.showTestStatus

manager.appButtonHandler("testMqtt")
children["PHL-42-bridge"].values.mqttStatus = "connection failed"
children["PHL-42-bridge"].values.connectionTestResult = JsonOutput.toJson([id: stateMap.testId, status: "connection failed"])
rendered.paragraphs.clear()
manager.mainPage()
assert rendered.paragraphs.any { it.contains("connection failed") }
assert !stateMap.showTestStatus

manager.appButtonHandler("testMqtt")
children["PHL-42-bridge"].values.mqttStatus = "connected"
children["PHL-42-bridge"].values.connectionTestResult = JsonOutput.toJson([id: stateMap.testId, status: "connected"])
rendered.inputs.clear()
rendered.paragraphs.clear()
manager.mainPage()
assert !rendered.options.containsKey("refreshInterval")
assert rendered.inputs.toString().contains("Broker URL")
assert rendered.paragraphs.any { it.contains("connected") }
assert !stateMap.showTestStatus
clock.time = 123456L
manager.testMqttConnection()
assert manager.mqttStatusDisplay("connected").contains("#16803c")
assert manager.mqttStatusDisplay("connection failed").contains("#dc3545")
assert manager.effectiveMqttStatus("connecting", 120000L) == "connection timed out"
assert manager.effectiveMqttStatus("connecting", 130000L) == "connecting"
assert manager.effectiveMqttStatus("connected", 120000L) == "connected"
def appManager = manager
def bridgeDevice = children["PHL-42-bridge"]
binding.setVariable("metadata", { Closure ignored -> })
binding.setVariable("device", bridgeDevice)
binding.setVariable("parent", [brokerConfig: { [base: "PetHubLocal"] }])
binding.setVariable("getChildDevices", { -> children.values().findAll { it != bridgeDevice } })
binding.setVariable("getChildDevice", { String id -> id == bridgeDevice.deviceNetworkId ? null : children[id] })
manager = new GroovyShell(binding).parse(new File("Hubitat/PetHubLocal/PetHubLocalMqttBridge.groovy"))
manager.run()
manager.metaClass.publishInsideOnly = { String mac, String pet, String enabled -> bridgeDevice.commands << [mac, pet, enabled] }
manager.metaClass.publishFlapCommand = { String mac, String action, String slot, String value ->
    bridgeDevice.commands << [mac, action, slot, value]
}
def send = { String topic, Map data -> manager.receiveMqtt(topic, JsonOutput.toJson(data)) }
def hub = "0011223344556677"
def door1 = "PetHubLocal/config/devices/" + hub + "/3001/config"
def door2 = "PetHubLocal/config/devices/" + hub + "/3002/config"
def config1 = [device_type: 6, mac: "AA:BB:CC:DD:EE:FF:00:11", name: "Catio", device_config: [lock_state: 6],
    tag_slots: [[pet_id: 123, confirmed: true, lock_state: 3], [pet_id: 456, confirmed: true, lock_state: 2]]]
def config2 = [device_type: 6, mac: "AA:BB:CC:DD:EE:FF:00:22", name: "Back Door", lock_state: 6,
    tag_slots: [[pet_id: 123, confirmed: true, lock_state: 2]]]
send(door1, config1)
send(door2, config2)
send("PetHubLocal/config/pets/123/config", [name: "Mia"])
send("PetHubLocal/config/pets/456/config", [name: "Nova"])
assert children.size() == 5 // bridge, two doors, two cats
def flap = children["PHLD-42-" + hub + "-3001"]
def flap2 = children["PHLD-42-" + hub + "-3002"]
def mia = children["PHLP-42-123"]
assert flap.values.flapMode == "unlocked"
assert mia.label == "Mia"
assert mia.values.accessMode == "mixed"
assert new JsonSlurper().parseText(flap2.values.registeredPets)[0].name == "Mia"

def movement = { String door, int location, long timestamp ->
    send("PetHubLocal/config/pets/123/hubs/" + hub + "/devices/" + door,
        [location: location, last_action_timestamp: timestamp])
}
movement("3001", 0, 100)
movement("3002", 1, 200)
movement("3001", 0, 150) // retained or delayed older message
assert mia.values.presence == "not present"
assert mia.values.lastDoor == "Back Door"
assert mia.values.lastActivity == "200"
// Nano reports the old state until the flap confirms a requested change.
config1.tag_slots[0].lock_state_req = 2
config1.tag_slots[0].lock_state_req_time = 12345
send(door1, config1)
assert mia.values.accessMode == "mixed"
assert mia.values.syncStatus == "awaiting flap"
config1.tag_slots[0].remove("lock_state_req")
send(door1, config1)

manager.receiveMqtt("PetHubLocal/ha/hub/" + hub + "/LWT", "online")
def bridge = children["PHL-42-bridge"]
manager.requestDoorPetAccess(flap2.deviceNetworkId, "123", "indoor only")
assert bridge.commands == [["AABBCCDDEEFF0022", "123", "true"]]
config2.tag_slots[0].lock_state = 3
send(door2, config2)
assert mia.values.accessMode == "indoor only"
assert flap2.values.syncStatus == "state reported"
manager.requestIndoorOnly(mia.deviceNetworkId, false)
assert bridge.commands.takeRight(2) == [["AABBCCDDEEFF0011", "123", "false"], ["AABBCCDDEEFF0022", "123", "false"]] ||
    bridge.commands.takeRight(2) == [["AABBCCDDEEFF0022", "123", "false"], ["AABBCCDDEEFF0011", "123", "false"]]
config1.tag_slots[0].lock_state = 2
send(door1, config1)
assert mia.values.syncStatus == "awaiting flap"
config2.tag_slots[0].lock_state = 2
send(door2, config2)
assert mia.values.accessMode == "normal"
assert mia.values.syncStatus == "state reported"
manager.requestFlapCommand(flap.deviceNetworkId, "mode", "1", "keep in")
assert bridge.commands.last() == ["AABBCCDDEEFF0011", "mode", "1", "keep in"]
flap.values.syncStatus = "state reported"
manager.requestFlapCommand(flap.deviceNetworkId, "start", "2", "22:30")
assert bridge.commands.last() == ["AABBCCDDEEFF0011", "start", "2", "22:30:00"]
flap.values.syncStatus = "state reported"
manager.requestCurfew(flap.deviceNetworkId, "1", "on", "20:00", "07:00")
assert bridge.commands.takeRight(3) == [
    ["AABBCCDDEEFF0011", "start", "1", "20:00:00"],
    ["AABBCCDDEEFF0011", "end", "1", "07:00:00"],
    ["AABBCCDDEEFF0011", "enabled", "1", "on"]
]
assert flap.pending.values == [curfew1Enabled: "on", curfew1Start: "20:00:00", curfew1End: "07:00:00"]
assert warnings.isEmpty()

// Upgrade: reuse one legacy device and flag duplicates without deleting them.
children.clear()
stateMap.clear()
children["PHL-42-bridge"] = bridgeDevice
def legacy1 = new TestChild(deviceNetworkId: "PHL-42-" + hub + "-3001-123", label: "Mia - Catio")
def legacy2 = new TestChild(deviceNetworkId: "PHL-42-" + hub + "-3002-123", label: "Mia - Back Door")
legacy1.data.autoLabel = legacy1.label
legacy2.data.autoLabel = legacy2.label
children[legacy1.deviceNetworkId] = legacy1
children[legacy2.deviceNetworkId] = legacy2
send("PetHubLocal/config/pets/123/config", [name: "Mia"])
send(door1, config1)
send(door2, config2)
assert !children.containsKey("PHLP-42-123")
assert legacy1.label == "Mia"
assert legacy2.values.syncStatus == "legacy duplicate - migrate automations"
manager.receiveMqtt("PetHubLocal/ha/hub/" + hub + "/LWT", "online")
int before = children["PHL-42-bridge"].commands.size()
manager.requestIndoorOnly(legacy2.deviceNetworkId, true)
assert children["PHL-42-bridge"].commands.size() == before
assert warnings.isEmpty()
children.clear()
stateMap.clear()
stateMap.testId = "123456-1"
appManager.testMqttConnection()
assert children.size() == 1
assert children["PHL-42-bridge"].values.lastTestId == "123456-1"
println "PetHubLocal multi-door discovery, routing and migration tests passed"
