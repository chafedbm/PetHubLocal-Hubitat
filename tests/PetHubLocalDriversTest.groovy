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
def bridge = new GroovyShell(bridgeBinding).parse(new File("PetHubLocalMqttBridge.groovy"))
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
def pet = new GroovyShell(petBinding).parse(new File("PetHubLocalPet.groovy"))
pet.run()
pet.setAccessMode("indoor only")
assert requests == [["pet", true]]
pet.markPending("on")
pet.applyPetState(JsonOutput.toJson([presence: "present", accessMode: "indoor only", flapMode: "unlocked"]))
assert events.contains([name: "presence", value: "present"])
assert events.contains([name: "switch", value: "on"])
assert events.contains([name: "syncStatus", value: "state reported"])
assert !stateMap.containsKey("pending")
println "PetHubLocal bridge and pet driver tests passed"
