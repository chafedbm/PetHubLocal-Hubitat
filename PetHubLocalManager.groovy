import groovy.json.JsonOutput
import groovy.json.JsonSlurper

definition(name: "PetHubLocal Manager", namespace: "local.pethublocal", author: "OpenAI",
    description: "Discovers cat flaps and pets and manages one MQTT connection.",
    category: "Convenience", version: appVer(), installOnOpen: true)

String appVer() { "4.0.0" }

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

private String baseTopic() { (topicBase ?: "PetHubLocal").toString().replaceAll('/+$', '') }

// Called only by the bridge driver. Credentials remain in the app settings.
def brokerConfig() {
    String base = baseTopic()
    if (!(base ==~ /[A-Za-z0-9_\/-]+/) || base.contains("//")) throw new IllegalArgumentException("Invalid topic base")
    return [base: base, url: broker?.toString(), user: mqttUser?.toString(), password: mqttPassword?.toString(),
        topics: [base + "/config/devices/+/+/config", base + "/config/pets/+/config",
                 base + "/config/pets/+/hubs/+/devices/+", base + "/ha/hub/+/LWT"]]
}
