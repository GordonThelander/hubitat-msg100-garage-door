/*
 * Meross MSG100 Garage Door
 * Namespace: Hubitat Integrations
 * Version: 2.3.1
 * Parent app: Meross MSG100 Garage Door Setup
 *
 * Controls a Meross MSG100 WiFi garage door opener directly over the LAN.
 * Single-channel device: channel 0 is the only door, so there is no
 * channel selector and no channel-index handling anywhere in this file.
 *
 * Uses asynchttpPost for LAN requests rather than HubAction/sendHubCommand
 * + parse(). The latter only routes an inbound response to a device's
 * parse() method when the Device Network ID is the hex-encoded IP of the
 * device; this integration's DNI is keyed off the Meross device UUID
 * instead, so that routing never fires. asynchttpPost correlates
 * request/response through its own callback mechanism and doesn't care
 * about DNI format.
 *
 * Disagreement warning (2.3.0): the parent app can name a reference contact
 * sensor on the same door (a driver cannot pick or subscribe to another
 * device itself). The app forwards that sensor's contact changes here, and
 * each refresh compares the opener's open/closed with it. A disagreement
 * longer than two minutes, or a contact change the opener never registered
 * (its lmTime did not move), sets stateMismatch to "true" and sends one
 * notification through the app; agreement clears it with one more.
 *
 * 2.3.1: with a reference sensor picked, door and contact show the sensor's
 * open/closed, not the opener's. On 20 Dec 2026 the opener's local answer
 * stuck at "open" while the sensor and the Meross cloud both said closed;
 * the opener's own reading now only drives the warning. With no reference
 * sensor picked, none of this runs and the door is what the opener reports.
 */

import groovy.json.JsonSlurper
import java.security.MessageDigest
import groovy.transform.Field

// A disagreement shorter than this is the opener's report lagging the door, not a fault.
@Field static final long MISMATCH_MS = 120000L
// The one re-check after a contact change or a new disagreement: just past MISMATCH_MS.
@Field static final int MISMATCH_CHECK_SECONDS = 125
// Off the Meross cloud for this long before it is worth a warning.
@Field static final long CLOUD_OFFLINE_MS = 300000L
// Scheduled polls land a few seconds either side of their interval; a 5-minute poll still counts as 5 minutes.
@Field static final long POLL_SLACK_MS = 15000L

metadata {
    definition(name: 'Meross MSG100 Garage Door', namespace: 'Hubitat Integrations', author: 'Gordon Thelander') {
        capability 'DoorControl'
        capability 'GarageDoorControl'
        capability 'Actuator'
        capability 'ContactSensor'
        capability 'Refresh'
        capability 'Polling'
        capability 'Initialize'

        attribute 'model', 'string'
        attribute 'firmware', 'string'
        attribute 'commStatus', 'enum', ['online', 'offline', 'unknown']
        attribute 'stateMismatch', 'enum', ['true', 'false']
        attribute 'stateMismatchDetail', 'string'
    }

    preferences {
        section('Device Selection') {
            input('deviceIp', 'text', title: 'Device IP address', required: true)
            input('uuid', 'text', title: 'Meross device UUID', required: true)
            input('key', 'password', title: 'Meross account key', required: true)
        }
        section('Polling') {
            input('pollFrequencySeconds', 'enum', title: 'Polling frequency', required: true, defaultValue: '300',
                  options: ['0': 'Disabled', '30': '30 seconds', '60': '1 minute', '300': '5 minutes', '600': '10 minutes', '900': '15 minutes', '1800': '30 minutes'])
            input('openVerifyDelaySeconds', 'number', title: 'Status re-check delay after open (seconds)', required: true, defaultValue: 5)
            input('closeVerifyDelaySeconds', 'number', title: 'Status re-check delay after close (seconds)', required: true, defaultValue: 20)
        }
        section('Logging') {
            input('debugLogging', 'bool', title: 'Enable debug logging', defaultValue: false)
        }
    }
}

def installed() {
    log.info('Installed')
    initialize()
}

def updated() {
    log.info('Updated')
    initialize()
}

def initialize() {
    logDebug('Initializing')
    unschedule()
    sendEvent(name: 'commStatus', value: 'unknown', isStateChange: false)
    schedulePolling()
    if (state.mmSince != null || state.lmAtContact != null) runIn(MISMATCH_CHECK_SECONDS, 'mismatchCheck', [overwrite: true])
    refresh()
}

def open() {
    log.info('Opening garage door')
    sendCommand(true)
}

def close() {
    log.info('Closing garage door')
    sendCommand(false)
}

def poll() {
    refresh()
    if ((state.pollScheduleMode ?: 'runIn') == 'runIn') {
        schedulePolling()
    }
}

def refresh() {
    if (!hasMinimumConfig()) {
        warnMissingConfig()
        return
    }
    try {
        sendMerossRequest('Appliance.System.All', 'GET', [:], 'refreshCallback', [:])
    } catch (Exception e) {
        log.error("refresh() failed: ${e}")
    }
}

private void sendCommand(boolean openRequested) {
    if (!hasMinimumConfig()) {
        warnMissingConfig()
        return
    }

    sendEvent(name: 'door', value: openRequested ? 'opening' : 'closing',
              descriptionText: "${device.displayName} is ${openRequested ? 'opening' : 'closing'}")

    try {
        def payload = [state: [open: openRequested ? 1 : 0, channel: 0, uuid: uuid]]
        sendMerossRequest('Appliance.GarageDoor.State', 'SET', payload, 'commandCallback', [open: openRequested])

        Integer verifyDelay = (openRequested ? openVerifyDelaySeconds : closeVerifyDelaySeconds) as Integer
        if (verifyDelay != null && verifyDelay > 0) {
            runIn(verifyDelay, 'refresh', [overwrite: true])
        }
    } catch (Exception e) {
        log.error("sendCommand(open=${openRequested}) failed: ${e}")
    }
}

private void sendMerossRequest(String namespace, String method, Map payload, String callback, Map callbackData) {
    def sign = buildSign()
    def body = [
        payload: payload,
        header : [
            messageId     : sign.messageId,
            method        : method,
            from          : "http://${deviceIp}/config",
            namespace     : namespace,
            triggerSrc    : 'hubitat',
            timestamp     : sign.timestamp,
            sign          : sign.sign,
            payloadVersion: 1,
            uuid          : uuid
        ]
    ]
    def params = [
        uri        : "http://${deviceIp}",
        path       : '/config',
        contentType: 'application/json',
        body       : body,
        headers    : [Connection: 'keep-alive']
    ]
    asynchttpPost(callback, params, callbackData)
}

def refreshCallback(resp, data) {
    if (resp?.hasError()) {
        sendEvent(name: 'commStatus', value: 'offline')
        log.warn("Garage door did not respond to status refresh: ${resp.getErrorMessage()}")
        return
    }
    if (!resp?.data?.trim()) {
        logDebug('refreshCallback() received an empty response body, ignoring')
        return
    }

    try {
        def body = new JsonSlurper().parseText(resp.data)
        def all = body?.payload?.all
        if (!all) {
            log.error('Garage door status response missing payload.all')
            return
        }

        def doorState = all.digest?.garageDoor?.getAt(0)
        String openerNow = null
        if (doorState != null) {
            boolean isOpen = doorState.open as boolean
            String now = isOpen ? 'open' : 'closed'
            openerNow = now
            if (state.refName) {
                // The reference sensor decides what is shown; the opener's reading is kept for the warning.
                state.openerDoor = now
                if (state.refContact in ['open', 'closed']) now = state.refContact
            }
            showDoor(now)
        }

        sendEvent(name: 'model', value: all.system?.hardware?.type, isStateChange: false)
        sendEvent(name: 'firmware', value: all.system?.firmware?.version, isStateChange: false)
        sendEvent(name: 'commStatus', value: 'online')
        state.lastRefresh = nowString()

        if (state.refName) {
            if (doorState?.lmTime != null) state.lmTime = doorState.lmTime as Long
            checkCloud(all.system?.online?.status)
            if (openerNow) checkReference(openerNow, true)
        }
    } catch (Exception e) {
        log.error("refreshCallback() failed to parse response: ${e}")
        sendEvent(name: 'commStatus', value: 'offline')
    }
}

def commandCallback(resp, data) {
    String which = data?.open ? 'open' : 'close'

    if (resp?.hasError()) {
        failCommand(which, "transport error: ${resp.getErrorMessage()}")
        return
    }

    String body = resp?.data?.toString()
    if (!body?.trim()) {
        failCommand(which, 'empty response body')
        return
    }

    Map parsed
    try {
        parsed = new JsonSlurper().parseText(body) as Map
    } catch (Exception e) {
        failCommand(which, "unparseable response: ${e}")
        return
    }

    if (parsed?.header?.method == 'ERROR') {
        def error = parsed?.payload?.error
        failCommand(which, "device rejected the command (code=${error?.code}): ${error?.detail ?: 'no detail'}")
        return
    }

    sendEvent(name: 'commStatus', value: 'online')
    logDebug("Garage door acknowledged the ${which} command")
}

private void failCommand(String which, String reason) {
    sendEvent(name: 'commStatus', value: 'offline')
    sendEvent(name: 'door', value: 'unknown')
    log.warn("Garage door did not acknowledge the ${which} command - ${reason}")
}

/*
 * Disagreement warning. Called by the parent app; nothing here reads another device.
 */

// The app names the reference sensor (or none) and its current contact, on its own Done.
def setReference(String id, String name, String contact) {
    if (id && id == state.refId) {
        // Same sensor, saved again (perhaps renamed): keep any open spell, just refresh its name and contact.
        state.refName = name
        if (contact in ['open', 'closed'] && contact != state.refContact) referenceContact(contact)
        else if (contact in ['open', 'closed']) showDoor(contact)
        return
    }
    boolean wasOn = state.mmOn == true
    ['openerDoor', 'refId', 'refName', 'refContact', 'refAt', 'refBefore', 'lmTime', 'lmAtContact', 'mmSince', 'mmOn', 'mmFrozenLm', 'offlineSince', 'offlineWarned'].each { state.remove(it) }
    unschedule('mismatchCheck')
    if (!id) {
        if (wasOn || device.currentValue('stateMismatch') != null) {
            sendEvent(name: 'stateMismatch', value: 'false', descriptionText: 'No reference sensor picked')
            sendEvent(name: 'stateMismatchDetail', value: 'No reference sensor picked')
            // Back to the opener's own reading now, not at the next poll.
            refresh()
        }
        return
    }
    state.refId = id
    state.refName = name
    state.refContact = contact
    sendEvent(name: 'stateMismatch', value: 'false', descriptionText: "Comparing with ${name}")
    sendEvent(name: 'stateMismatchDetail', value: "Comparing with ${name}")
    if (contact in ['open', 'closed']) showDoor(contact)
    // One reading now: the opener's own value and lmTime, known before the first contact change.
    refresh()
}

// The reference sensor's contact changed; the app forwards the value.
def referenceContact(String contact) {
    if (!state.refName || !(contact in ['open', 'closed'])) return
    // The opener's lmTime and the contact before this movement, judged once at the re-check: if the contact
    // ended somewhere else and lmTime has not moved by then, the opener never registered the door moving.
    // A bounce that ends where it started is not a movement.
    if (state.lmAtContact == null && state.lmTime != null) {
        state.lmAtContact = state.lmTime
        state.refBefore = state.refContact
    }
    state.refContact = contact
    state.refAt = now()
    showDoor(contact)
    runIn(MISMATCH_CHECK_SECONDS, 'mismatchCheck', [overwrite: true])
    checkReference(state.openerDoor, false)
}

// One fresh reading of the opener, only when a contact change or a disagreement is pending.
def mismatchCheck() {
    refresh()
}

private void checkReference(String opener, boolean fresh) {
    String ref = state.refContact
    // Opening, closing or unknown: no verdict until the opener settles.
    if (!(opener in ['open', 'closed']) || !(ref in ['open', 'closed'])) return
    long t = now()
    boolean disagree = opener != ref

    if (disagree) {
        if (state.mmSince == null) {
            state.mmSince = t
            runIn(MISMATCH_CHECK_SECONDS, 'mismatchCheck', [overwrite: true])
        }
    } else if (state.mmSince != null) {
        state.remove('mmSince')
    }

    boolean frozen = false
    if (fresh && state.lmAtContact != null && state.refAt != null && t - (state.refAt as Long) >= MISMATCH_MS) {
        frozen = state.lmTime != null && (state.lmTime as Long) == (state.lmAtContact as Long) && ref != state.refBefore
        state.remove('lmAtContact')
        state.remove('refBefore')
        // An open spell whose door has since moved unseen: keep it until the opener's lmTime moves again.
        if (frozen && state.mmOn == true) state.mmFrozenLm = state.lmTime
    }

    if (state.mmOn != true) {
        boolean longDisagree = disagree && t - (state.mmSince as Long) >= MISMATCH_MS
        // A raise needs a fresh opener reading: a stored one may only be lagging the door.
        if (fresh && (longDisagree || frozen)) {
            String detail = frozen && !longDisagree ?
                "Opener says ${opener} and did not register ${state.refName} changing to ${ref} at ${fmtTime(state.refAt as Long)}" :
                "Opener says ${opener}, ${state.refName} says ${ref}, since ${fmtTime(state.mmSince as Long)}"
            state.mmOn = true
            if (frozen) state.mmFrozenLm = state.lmTime
            sendEvent(name: 'stateMismatch', value: 'true', descriptionText: detail)
            sendEvent(name: 'stateMismatchDetail', value: detail)
            log.warn("${device.displayName}: ${detail}. Showing ${ref}, from ${state.refName}.")
            parent?.notifyDisagreement("${device.displayName}: ${detail}. Showing ${ref}, from ${state.refName}.")
        }
    } else if (fresh && !disagree && (state.mmFrozenLm == null || state.lmTime != state.mmFrozenLm)) {
        // Resolved on a fresh reading once they agree and, if the opener had frozen, its lmTime has moved again.
        // A stored reading may be a frozen one that the door happens to match now.
        String detail = "Opener and ${state.refName} agree: ${opener}"
        state.remove('mmOn')
        state.remove('mmFrozenLm')
        sendEvent(name: 'stateMismatch', value: 'false', descriptionText: detail)
        sendEvent(name: 'stateMismatchDetail', value: detail)
        log.info("${device.displayName}: ${detail} - resolved")
        parent?.notifyDisagreement("${device.displayName}: resolved - ${detail}.")
    }
    if (!disagree && state.mmOn != true && state.lmAtContact == null) unschedule('mismatchCheck')
}

// system.online.status from Appliance.System.All: 1 means connected to the Meross cloud.
private void checkCloud(status) {
    if (status == null) return
    long t = now()
    if (status.toString() == '1') {
        if (state.offlineWarned) log.info("${device.displayName} is back on the Meross cloud")
        state.remove('offlineSince')
        state.remove('offlineWarned')
        return
    }
    if (state.offlineSince == null) {
        state.offlineSince = t
    } else if (!state.offlineWarned && t - (state.offlineSince as Long) >= CLOUD_OFFLINE_MS - POLL_SLACK_MS) {
        state.offlineWarned = true
        String detail = "the opener has been off the Meross cloud (status ${status}) since ${fmtTime(state.offlineSince as Long)}; its reported state may be stale"
        log.warn("${device.displayName}: ${detail}")
        parent?.notifyDisagreement("${device.displayName}: ${detail}.")
    }
}

private String fmtTime(Long ms) {
    def tz = location?.timeZone ?: TimeZone.getTimeZone('UTC')
    return ms == null ? 'unknown' : new Date(ms).format('yyyy-MM-dd HH:mm', tz)
}

// Events only on a real change (Hubitat drops a repeat value), so every poll no longer re-writes
// door and contact and buries the opens and closes in the device's short event history.
private void showDoor(String value) {
    if (device.currentValue('door') != value) log.info("${device.displayName} is ${value}")
    sendEvent(name: 'door', value: value, descriptionText: "${device.displayName} is ${value}")
    sendEvent(name: 'contact', value: value, descriptionText: "${device.displayName} is ${value}")
}

private void schedulePolling() {
    Integer seconds = parseIntOrDefault(pollFrequencySeconds, 300)
    unschedule('poll')

    if (seconds <= 0) {
        state.pollScheduleMode = 'disabled'
        logDebug('Polling disabled')
        return
    }

    switch (seconds) {
        case 60:
            state.pollScheduleMode = 'recurring'
            runEvery1Minute('poll')
            break
        case 300:
            state.pollScheduleMode = 'recurring'
            runEvery5Minutes('poll')
            break
        case 600:
            state.pollScheduleMode = 'recurring'
            runEvery10Minutes('poll')
            break
        case 900:
            state.pollScheduleMode = 'recurring'
            runEvery15Minutes('poll')
            break
        case 1800:
            state.pollScheduleMode = 'recurring'
            runEvery30Minutes('poll')
            break
        default:
            state.pollScheduleMode = 'runIn'
            runIn(seconds, 'poll', [overwrite: true])
            break
    }
    logDebug("Polling scheduled every ${seconds} seconds (mode=${state.pollScheduleMode})")
}

private boolean hasMinimumConfig() {
    return settingPresent(deviceIp) && settingPresent(uuid) && settingPresent(key)
}

private void warnMissingConfig() {
    sendEvent(name: 'commStatus', value: 'unknown', isStateChange: false)
    log.warn("Missing configuration - deviceIp=${settingPresent(deviceIp)}, uuid=${settingPresent(uuid)}, key=${settingPresent(key)}")
}

private boolean settingPresent(value) {
    return value != null && value.toString().trim().length() > 0
}

private Integer parseIntOrDefault(value, Integer defaultValue) {
    try {
        return value == null ? defaultValue : value.toString().toInteger()
    } catch (Exception ignored) {
        return defaultValue
    }
}

private Map buildSign() {
    def chars = ('a'..'z') + ('0'..'9')
    def random = new Random()
    String randomString = (1..16).collect { chars[random.nextInt(chars.size())] }.join()

    long currentTime = (now() / 1000L) as long
    String messageId = md5Hex(randomString + currentTime.toString())
    String sign = md5Hex(messageId + key + currentTime.toString())

    return [messageId: messageId, sign: sign, timestamp: currentTime]
}

private String md5Hex(String value) {
    MessageDigest digest = MessageDigest.getInstance('MD5')
    digest.update(value.bytes)
    return new BigInteger(1, digest.digest()).toString(16).padLeft(32, '0')
}

private String nowString() {
    def tz = location?.timeZone ?: TimeZone.getTimeZone('UTC')
    return new Date().format('yyyy-MM-dd HH:mm:ss', tz)
}

private void logDebug(String msg) {
    if (debugLogging) {
        log.debug(msg)
    }
}
