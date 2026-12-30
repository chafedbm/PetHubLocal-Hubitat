import groovy.json.JsonOutput
import groovy.json.JsonSlurper

class TestChild {
    String deviceNetworkId
    String label
    Map values = [:]
    Map data = [:]
    List commands = []
    void updateDataValue(String key, String value) { data[key] = value }
    String getDataValue(String key) { data[key] }
    void setLabel(String value) { label = value }
    Object currentValue(String key) { values[key] }
    void applyPetState(String json) { values.putAll(new JsonSlurper().parseText(json)) }
    void markPending(String desired) { values.syncStatus = "awaiting flap" }
    void failPending() { values.syncStatus = "command failed" }
    void connectBroker() { values.mqttStatus = "connected" }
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
def manager = new GroovyShell(binding).parse(new File("PetHubLocalManager.groovy"))
manager.run()
manager.initialize()
manager.appButtonHandler("testMqtt")
assert scheduled == [[2, "testMqttConnection", [overwrite: true]]]
manager.mainPage()
assert rendered.options.refreshInterval == 3
assert rendered.inputs.toString().contains("editMqttSettings")
assert !rendered.inputs.toString().contains("Broker URL")
clock.time += 25000L
children["PHL-42-bridge"].values.mqttStatus = "authentication rejected"
rendered.paragraphs.clear()
manager.mainPage()
assert rendered.options.refreshInterval == 3
assert rendered.paragraphs.any { it.contains("authentication rejected") }
children["PHL-42-bridge"].values.mqttStatus = "connected"
rendered.inputs.clear()
rendered.paragraphs.clear()
manager.mainPage()
assert !rendered.options.containsKey("refreshInterval")
assert rendered.inputs.toString().contains("Broker URL")
assert rendered.paragraphs.any { it.contains("connected") }
assert !stateMap.showTestStatus
clock.time = 123456L
rendered.inputs.clear()
manager.appButtonHandler("editMqttSettings")
manager.mainPage()
assert !rendered.options.containsKey("refreshInterval")
assert rendered.inputs.toString().contains("Broker URL")
assert scheduled.size() == 1
manager.testMqttConnection()
assert manager.mqttStatusDisplay("connected").contains("#16803c")
assert manager.mqttStatusDisplay("connection failed").contains("#dc3545")
assert manager.effectiveMqttStatus("connecting", 120000L) == "connection timed out"
assert manager.effectiveMqttStatus("connecting", 130000L) == "connecting"
assert manager.effectiveMqttStatus("connected", 120000L) == "connected"
def send = { String topic, Map data -> manager.receiveMqtt(topic, JsonOutput.toJson(data)) }
def hub = "0011223344556677"
send("PetHubLocal/config/devices/" + hub + "/3001/config",
    [device_type: 6, mac: "AA:BB:CC:DD:EE:FF:00:11", name: "Catio",
     lock_state: 6, tag_slots: [[pet_id: 123, confirmed: true, lock_state: 3],
                              [pet_id: 456, confirmed: true, lock_state: 2]]])
assert children.size() == 4
def flap = children["PHLD-42-" + hub + "-3001"]
assert flap.values.flapMode == "unlocked"
send("PetHubLocal/config/pets/123/config", [name: "Mia"])
def mia = children["PHL-42-" + hub + "-3001-123"]
assert mia.label == "Mia - Catio"
assert mia.values.accessMode == "indoor only"
send("PetHubLocal/config/pets/123/hubs/" + hub + "/devices/3001", [location: 0, last_action_timestamp: 42])
assert mia.values.presence == "present"
manager.receiveMqtt("PetHubLocal/ha/hub/" + hub + "/LWT", "online")
manager.requestIndoorOnly(mia.deviceNetworkId, false)
assert children["PHL-42-bridge"].commands == [["AABBCCDDEEFF0011", "123", "false"]]
manager.requestFlapCommand(flap.deviceNetworkId, "mode", "1", "keep in")
assert children["PHL-42-bridge"].commands.last() == ["AABBCCDDEEFF0011", "mode", "1", "keep in"]
flap.values.syncStatus = "state reported"
manager.requestFlapCommand(flap.deviceNetworkId, "start", "2", "22:30")
assert children["PHL-42-bridge"].commands.last() == ["AABBCCDDEEFF0011", "start", "2", "22:30:00"]
assert warnings.isEmpty()
println "PetHubLocal discovery and routing tests passed"
