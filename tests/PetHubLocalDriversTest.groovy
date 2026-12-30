import groovy.json.JsonOutput
import groovy.json.JsonSlurper

def published = []
def mqtt = [isConnected: { true }, publish: { String topic, String payload, int qos, boolean retained ->
    published << [topic: topic, payload: new JsonSlurper().parseText(payload), qos: qos, retained: retained]
}]
def bridgeBinding = new Binding([
    metadata: { Closure ignored -> }, interfaces: [mqtt: mqtt],
    parent: [brokerConfig: { [base: "PetHubLocal"] }]
])
def bridge = new GroovyShell(bridgeBinding).parse(new File("Hubitat/PetHubLocal/PetHubLocalMqttBridge.groovy"))
bridge.run()
assert bridge.mqttFailureStatus("Bad user name or password") == "authentication rejected"
assert bridge.mqttFailureStatus("Not authorized to connect") == "authentication rejected"
assert bridge.mqttFailureStatus("Connection timed out") == "connection failed"
assert bridge.mqttFailureStatus(null) == "connection failed"
assert bridge.validBrokerUrl("tcp://192.168.1.100:1883")
assert bridge.validBrokerUrl("tcp://blueiris:1883")
assert !bridge.validBrokerUrl("192.168.1.100")
assert !bridge.validBrokerUrl("mqtt://192.168.1.100:1883")
assert !bridge.validBrokerUrl("tcp://192.168.1.100:99999")
assert !bridge.validBrokerUrl("tcp://user:password@192.168.1.100:1883")
bridge.publishInsideOnly("AABBCCDDEEFF0011", "123", "true")
assert published == [[topic: "PetHubLocal/api/device/AABBCCDDEEFF0011/setinsideonly",
                      payload: [pet_id: 123, inside_only: true], qos: 1, retained: false]]
bridge.publishFlapCommand("AABBCCDDEEFF0011", "mode", "1", "keep in")
assert published.last().topic == "PetHubLocal/api/device/AABBCCDDEEFF0011/setlockstate"
assert published.last().payload == [lockstate: "keepin", send: true]
bridge.publishFlapCommand("AABBCCDDEEFF0011", "enabled", "2", "on")
assert published.last().payload == [slot: 2, enabled: true]
bridge.publishFlapCommand("AABBCCDDEEFF0011", "start", "2", "22:30:00")
assert published.last().payload == [slot: 2, start: "22:30:00"]
try {
    bridge.publishInsideOnly("bad", "123", "true")
    assert false
} catch (IllegalArgumentException expected) { }

def events = []
def requests = []
def stateMap = [:]
def petBinding = new Binding([
    metadata: { Closure ignored -> }, state: stateMap, device: [deviceNetworkId: "pet"],
    parent: [requestIndoorOnly: { String id, boolean enabled -> requests << [id, enabled] }],
    sendEvent: { Map event -> events << event }, runIn: { int seconds, String method, Map options -> },
    unschedule: { String ignored -> }
])
def pet = new GroovyShell(petBinding).parse(new File("Hubitat/PetHubLocal/PetHubLocalPet.groovy"))
pet.run()
pet.setAccessMode("indoor only")
assert requests == [["pet", true]]
pet.markPending("on")
pet.applyPetState(JsonOutput.toJson([presence: "present", accessMode: "indoor only", flapMode: "unlocked"]))
assert events.contains([name: "presence", value: "present"])
assert events.contains([name: "switch", value: "on"])
assert events.contains([name: "syncStatus", value: "state reported"])
assert !stateMap.containsKey("pending")
pet.markPending("off")
pet.applyPetState(JsonOutput.toJson([accessMode: "indoor only", syncStatus: "awaiting flap"]))
assert events.contains([name: "syncStatus", value: "awaiting flap"])
assert stateMap.pending == "off"
pet.applyPetState(JsonOutput.toJson([accessMode: "mixed", lastDoor: "Back Door"]))
assert stateMap.pending == "off"
assert events.contains([name: "switch", value: "off"])
assert events.contains([name: "lastDoor", value: "Back Door"])
pet.applyPetState(JsonOutput.toJson([accessMode: "normal"]))
assert !stateMap.containsKey("pending")

def doorEvents = []
def doorRequests = []
def doorState = [:]
def doorBinding = new Binding([
    metadata: { Closure ignored -> }, state: doorState, device: [deviceNetworkId: "door"],
    parent: [requestDoorPetAccess: { String id, String petId, String mode -> doorRequests << [id, petId, mode] }],
    sendEvent: { Map event -> doorEvents << event }, runIn: { int seconds, String method, Map options -> },
    unschedule: { String ignored -> }
])
def door = new GroovyShell(doorBinding).parse(new File("Hubitat/PetHubLocal/PetHubLocalCatFlap.groovy"))
door.run()
door.setPetAccess("123", "indoor only")
assert doorRequests == [["door", "123", "indoor only"]]
door.markPending(JsonOutput.toJson([attribute: "petAccess", value: '{"123":"indoor only"}']))
door.applyPetState(JsonOutput.toJson([petAccess: '{"123":"indoor only"}']))
assert !doorState.containsKey("pending")
assert doorEvents.contains([name: "syncStatus", value: "state reported"])
println "PetHubLocal bridge and pet driver tests passed"

def clock = [time: 1000L]
def connectionState = [:]
def jobs = []
def connectionEvents = []
def transport = [
    connected: false,
    disconnect: { clock },
]
transport.disconnect = { transport.connected = false }
transport.isConnected = { transport.connected }
transport.connect = { String url, String client, String user, String password -> }
transport.subscribe = { String topic -> }
def connectionBinding = new Binding([
    metadata: { Closure ignored -> }, state: connectionState, device: [id: 7],
    interfaces: [mqtt: transport], now: { -> clock.time },
    parent: [brokerConfig: { [url: "tcp://broker:1883", user: "user", password: "test", topics: ["PetHubLocal/#"]] },
             bridgeStatus: { String ignored -> }],
    unschedule: { -> }, runIn: { int delay, String method, Map options -> jobs << [delay, method, options] },
    runEvery1Minute: { String ignored -> }, sendEvent: { Map event -> connectionEvents << event }
])
def connectionBridge = new GroovyShell(connectionBinding).parse(new File("Hubitat/PetHubLocal/PetHubLocalMqttBridge.groovy"))
connectionBridge.run()
connectionBridge.connectBroker()
assert connectionState.mqttPhase == "connecting"
assert jobs.any { it[0] == 5 && it[1] == "connectionWatchdog" }
clock.time = 6000L
connectionBridge.connectionWatchdog([attempt: 1L])
assert connectionState.mqttPhase == "connection timed out"
connectionBridge.mqttClientStatus("Status: Connection succeeded")
assert connectionState.mqttPhase == "connection timed out"
connectionBridge.connectBroker()
transport.connected = true
connectionBridge.connectionWatchdog([attempt: 1L])
assert connectionState.mqttPhase == "connecting"
connectionBridge.connectionWatchdog([attempt: 2L])
assert connectionState.mqttPhase == "connected"
connectionBridge.connectBrokerForTest("123456-1")
connectionBridge.mqttClientStatus("Error: Bad user name or password")
def results = connectionEvents.findAll { it.name == "connectionTestResult" }
assert new JsonSlurper().parseText(results.last().value) == [id: "123456-1", status: "authentication rejected"]
connectionBridge.connectBroker()
assert connectionEvents.count { it.name == "connectionTestResult" } == results.size()
println "PetHubLocal connection watchdog tests passed"
