package com.hunt.core.detect

/**
 * What a finding most likely is, how sure Hunt is, and how to check — from the evidence it has.
 * Port of sentinel/describe.py (identical wording and scores; golden tests keep them in step).
 */
object Describe {
    val likelihoodScore = mapOf("confirmed" to 97, "very likely" to 90, "likely" to 78, "possible" to 55, "unlikely" to 20)
    private const val QUIET_SCORE_CAP = 35

    private fun likelihoodFor(points: Int) = when {
        points >= 3 -> "very likely"
        points == 2 -> "likely"
        points == 1 -> "possible"
        else -> "unlikely"
    }

    fun wifiChannelFor(mhz: Double): Int? = when {
        mhz in 2400.0..2484.0 -> pyRound((mhz - 2407) / 5).toInt().coerceIn(1, 13)
        mhz in 5150.0..5895.0 -> pyRound((mhz - 5000) / 5).toInt()
        else -> null
    }

    private fun cotravelSpots(detail: String): Int =
        Regex("""\[CO-TRAVEL: seen in (\d+) locations\]""").find(detail)?.groupValues?.get(1)?.toInt() ?: 0

    private val droneConfirm = listOf(
        "Listen and look: drones are usually 30–120 m up; turn your directional antenna until the meter peaks.",
        "Check your Wi-Fi list for a network on this channel — if one is there, it's Wi-Fi.",
        "Modern drones broadcast Remote ID; if Hunt picks it up you'll see the exact drone and pilot position.",
    )

    fun assess(kind: String, tier: Tier, freqMHz: Double, protocol: String, deviceId: String, detail: String, factors: List<String>): Assessment {
        val plus = factors.filter { it.startsWith("+") }.map { it.drop(1) }.toMutableList()
        val minus = factors.filter { it.startsWith("-") }.map { it.drop(1) }.toMutableList()
        val corroborated = factors.any { "Correlated RC + Video" in it }
        val spots = cotravelSpots(detail)
        val muted = "[Marked as yours here]" in detail
        val ch = wifiChannelFor(freqMHz)
        val multi = factors.any { "Multi-anomaly" in it }
        var points = 0
        var most: String
        var also = emptyList<String>()
        var confirm = emptyList<String>()
        val remoteId = "ASTM F3411" in protocol || "OpenDroneID" in protocol || "Remote ID" in protocol
        when {
            kind == "drone_link" && remoteId -> {
                most = if (deviceId.isEmpty()) "Drone broadcasting Remote ID" else "Drone broadcasting Remote ID ($deviceId)"
                confirm = listOf("The Remote ID broadcast includes the drone's GPS position (and often the pilot's) — shown on the map.")
                points = 99
            }
            kind == "rc_2g4" && remoteId -> {
                most = "Drone pilot's position, from the drone's Remote ID broadcast"
                confirm = listOf("Remote ID reports where the controller/pilot is standing.")
                points = 99
            }
            kind == "drone_link" && (protocol.endsWith("Wi-Fi Link") || protocol.endsWith("Wi-Fi Telemetry")) -> {
                most = if (deviceId.isEmpty()) "A drone's own Wi-Fi network" else "A drone's own Wi-Fi network ($deviceId)"
                also = listOf("A Wi-Fi network that happens to use a drone-maker name or chipset")
                confirm = listOf("The network name / maker prefix matched a drone; check the SSID in your Wi-Fi list.")
                points = 2
            }
            kind == "drone_link" -> {
                when {
                    "Walksnail" in protocol -> {
                        most = "Digital FPV video transmitter (Walksnail Avatar / HDZero) — $deviceId"
                        also = listOf("Wi-Fi access point on a 20 MHz channel", "5.8 GHz wireless video sender / camera")
                        points = if (tier == Tier.LOUD) 1 else 0
                    }
                    "non-drone band" in protocol -> {
                        most = if (ch != null) "Wi-Fi access point on DFS channel $ch (or nearby)" else "Wi-Fi or a wireless video sender"
                        also = listOf("5.8 GHz wireless video sender / security camera", "Analog FPV or digital FPV video")
                        minus += "${String.format("%.0f", freqMHz)} MHz is outside DJI's 5725–5850 MHz video band"
                    }
                    protocol.startsWith("Wi-Fi") -> {
                        most = if (ch != null) "Busy Wi-Fi network on channel $ch" else "Busy Wi-Fi network"
                        also = listOf("Drone video link that happens to sit on a Wi-Fi channel")
                    }
                    "Unconfirmed" in protocol -> {
                        most = "Short wideband burst (not enough data yet)"
                        also = listOf("Wi-Fi traffic", "Start of a drone video link")
                    }
                    else -> {
                        val mode = Regex("""(\d+) MHz mode""").find(deviceId)?.value
                        most = "DJI drone video downlink (OcuSync / O2 / O3 / O4" + (if (mode != null) ", $mode)" else ")")
                        also = listOf("Wi-Fi access point using an unusual channel or width", "Other drone video (Autel SkyLink, digital FPV)", "Wireless video sender / camera")
                        points = if (tier == Tier.LOUD) 1 else 0
                    }
                }
                confirm = droneConfirm
            }
            kind == "fpv_video" -> {
                val name = Bands.fpvChannelName(freqMHz)
                most = "Analog FPV video transmitter (5.8 GHz FM video" + (if (name != null) ", channel $name)" else ")")
                also = listOf("5.8 GHz analog wireless camera / baby monitor / video sender", "Wi-Fi on a nearby channel")
                points = if (tier == Tier.LOUD) 1 else 0
                confirm = listOf("An FPV goggle or 5.8 GHz receiver tuned to ${name ?: String.format("%.0f MHz", freqMHz)} would show the picture.",
                    "FPV quads are loud and fast — listen for high-pitched motors.")
            }
            kind == "rc_2g4" -> {
                most = if ("Narrow" in deviceId) "Drone/RC controller (ELRS 2.4 / Ghost / DSMX class)" else "Drone/RC controller (DJI RC / FrSky class)"
                also = listOf("Bluetooth Classic device (headphones, car audio, phone)", "Zigbee / Thread smart-home devices", "Fragments of Wi-Fi traffic")
                confirm = listOf("On its own this is weak: it matters with a drone video link at the same time, or if it follows you.",
                    "Operator mode + walking: a pilot's controller gets stronger as you approach a person on the ground.")
            }
            kind == "rc_900" -> {
                most = "915–928 MHz hopping traffic: ELRS 900 / Crossfire control, or LoRaWAN sensors and smart meters"
                also = listOf("Meshtastic / LoRa radios", "Smart meters (very common in AU 915–928 MHz)")
                confirm = listOf("If it is here all day (night included) it's infrastructure, not a drone.",
                    "A drone's 900 MHz control only matters together with its video link.")
            }
            kind == "tracker_burst" -> {
                if (spots >= 2) {
                    most = "Possible GPS tracker travelling with you (heard at $spots different places)"
                    also = listOf("A device you carry yourself (phone accessory, Meshtastic, tag)", "Smart meters along your route")
                } else {
                    most = "Smart meter, LoRaWAN sensor or Meshtastic node at this spot"
                    also = listOf("GPS tracker (only a concern if it follows you — Co-Travel)")
                }
                confirm = listOf("Check your car/bag for tags; Hunt flags Co-Travel if the same beacon shows up at 2+ places you go.")
            }
            kind == "hopping" -> {
                most = "Bursty Wi-Fi caught by the sweep"
                also = listOf("Frequency-hopping video or control link")
                confirm = listOf("Ignore unless a drone video link or controller shows up too.")
            }
            kind == "rf_jammer" -> {
                most = "Broadband interference or the HackRF overloading on a very strong nearby signal"
                also = listOf("Deliberate jammer (rare; illegal in Australia)")
                points = 1
                confirm = listOf("Move the HackRF away from the phone/router: if it disappears it was overload, not a jammer.",
                    "A real jammer also knocks out your phone's Wi-Fi/GPS/mobile signal.")
            }
            kind == "rx_artefact" -> {
                most = "HackRF ghost signals from a strong transmitter right next to the antenna"
                confirm = listOf("Move the HackRF/antenna 1–2 m away from the phone and router, or lower the LNA gain.")
            }
            kind == "cell_narrow" -> {
                val arfcn = "ARFCN" in deviceId || "ARFCN" in protocol
                most = if (multi) "2G (GSM) base station — 2G is switched off in Australia, so a cell-site simulator forcing phones to 2G is a real possibility"
                else "Narrowband carrier: NB-IoT / LTE-M guard-band carrier or a receiver spur"
                also = if (multi) listOf("NB-IoT / LTE-M carrier next to a strong new tower") else listOf("Cell-site simulator forcing a 2G downgrade")
                points = (if (arfcn) 1 else 0) + (if (multi) 2 else 0)
                confirm = listOf("Look at your phone: in Australia it should never show 2G / 'E' / 'GSM'.",
                    "Hunt's Cell tab shows the phone's serving cell; a sudden unknown cell ID next to you is the red flag.")
            }
            kind == "cell_new" -> {
                most = "Network change: a tower carrier switching on or getting busier (evening load)"
                also = listOf("Fake base station (only with other anomalies)")
                confirm = listOf("If phones stay on 4G/5G with normal service and calls, it's the network.")
            }
            kind == "cell_overload" -> {
                most = if (multi) "Close-range cell-site simulator overpowering local towers"
                else "A carrier far stronger than any normal tower here — a nearby small cell / repeater, or a cell-site simulator"
                also = listOf("You are right next to a real tower or indoor repeater")
                points = 1 + (if (multi) 2 else 0)
                confirm = listOf("Walk 100–200 m: a real tower's level changes slowly, a portable simulator nearby changes fast.",
                    "Check the phone's network type and cell ID in Hunt's Cell tab.")
            }
            kind == "camera_analog" -> {
                most = "Analog wireless camera or video sender"
                also = listOf("Baby monitor / AV sender (TV to another room)") +
                    (if (freqMHz > 5600) listOf("FPV drone video (5.8 GHz)") else emptyList()) +
                    (if (freqMHz in 2400.0..2500.0) listOf("Wi-Fi on an overlapping channel") else emptyList())
                points = when (tier) { Tier.LOUD -> 2; Tier.NOTIFY -> 1; else -> 0 }
                confirm = listOf("Walk the room with the meter: it peaks right next to the camera (often in a smoke alarm, clock, charger or vent).",
                    "Analog video is unencrypted: Hunt's Verify can show the picture it is sending.",
                    "Switch suspect devices off one at a time and watch the carrier disappear.")
            }
            kind == "camera_wifi" -> {
                val ownNet = factors.firstOrNull { it.startsWith("-Matches Wi-Fi ") }?.removePrefix("-Matches Wi-Fi ")
                val camNet = factors.any { "matches a camera fingerprint" in it }
                most = when {
                    camNet -> "Wi-Fi camera streaming (its network matches a camera maker)"
                    ownNet != null -> "Wi-Fi network $ownNet or a device on it (router, TV, phone)"
                    else -> "Device streaming over Wi-Fi nearby (camera, smart TV, router or phone)"
                }
                also = listOf("Wi-Fi security camera uploading video", "Your own router right next to you")
                points = 1
                confirm = listOf("Walk the room: the meter peaks at the streaming device.",
                    "Check your router's client list for unknown devices; Hunt's Wi-Fi tab lists camera-maker networks nearby.")
            }
            kind == "cell_uplink" -> {
                val own = factors.any { "Your phone is transmitting" in it }
                val far = factors.any { "elsewhere in the building" in it }
                val phonesNear = factors.any { "Phones heard on Bluetooth" in it }
                most = when {
                    own -> "Probably your own phone (it is on mobile data)"
                    far -> "A phone elsewhere in the building (weak or occasional bursts)"
                    phonesNear -> "Probably one of the phones heard on Bluetooth nearby"
                    else -> "Cellular device transmitting nearby (4G camera, tracker or phone)"
                }
                also = if (own) listOf("A 4G/SIM camera or tracker in the room")
                    else listOf("Someone else's phone nearby", "A 4G/SIM camera or tracker")
                points = if (own) 0 else 1
                confirm = listOf("Turn on airplane mode and sweep again; a hidden 4G device keeps sending on a schedule.",
                    "Walk the room with the meter: bursts are strongest next to the transmitter.")
            }
            kind == "gov_radio" -> {
                most = "Emergency-services or other government two-way radio nearby"
                also = listOf("Police, ambulance or fire/SES radio (handheld or vehicle)",
                    "Council, rail, utility, security or corrections radio (same band)",
                    "A strong nearby transmitter overloading the receiver")
                points = when (tier) { Tier.LOUD -> 2; Tier.NOTIFY -> 1; else -> 0 }
                confirm = listOf("Look for emergency vehicles; level rising while you stay put means it is coming closer.",
                    "Lock it on Track and turn slowly: the direction finder points toward the radio.",
                    "Which agency it is needs decoding the radio header (planned Verify feature).")
            }
            kind == "uhf_cb" -> {
                most = "Someone talking on UHF CB nearby"
                also = listOf("Road-work crew or traffic controller", "Truck, 4WD or caravan convoy", "Farm, building site or event staff")
                points = 0
                confirm = listOf("Look for road works, stop/slow signs or heavy vehicles.",
                    "Lock it on Track and turn slowly: the direction finder points toward the radio.")
            }
            kind == "vhf_radio" -> {
                most = "Someone transmitting on VHF two-way radio nearby"
                also = listOf("Rural fire brigade, SES or council crew", "Pager transmitter (fire stations page crews on VHF)", "Boat, farm, rail or taxi radio")
                points = 0
                confirm = listOf("Look for a fire truck, SES or council vehicle; a fire station nearby pages on VHF.",
                    "Lock it on Track and turn slowly: the direction finder points toward the radio.")
            }
            kind == "police_ble" -> {
                if ("burst" in protocol.lowercase()) {
                    most = "Police equipment (Axon body camera / Taser) sending an activation trigger burst"
                    also = listOf("Holster or lightbar trigger test nearby", "Trigger burst does not prove any camera is recording")
                    points = 3
                    confirm = listOf("Signal strength rises as you get closer; activation bursts last a few seconds after a trigger.")
                } else {
                    most = "Police equipment nearby (Axon body camera / Taser)"
                    also = listOf("Security guard or transit officer with Axon gear", "Equipment left in a parked vehicle")
                    points = 2
                    confirm = listOf("Signal strength rises as you get closer; Axon devices advertise continuously.")
                }
            }
            kind == "ble_spam" -> {
                most = "Bluetooth pairing flood (BLE spammer such as Flipper Zero or ESP32)"
                also = listOf("Busy retail/demo area with many headphones pairing at once (rare at tight RSSI spread)")
                points = 3
                confirm = listOf("Check whether nearby phones are receiving unsolicited pairing pop-ups.",
                    "Tight signal-strength spread across many random MACs points to one nearby transmitter.")
            }
            kind == "surveillance_kit" -> {
                most = "Multiple co-located surveillance or emergency-services radios acting together"
                also = listOf("Unrelated emergency vehicle passing near fixed roadside infrastructure")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Inspect the paired signals in the evidence — independent sensors agreeing is much stronger than one alert alone.")
            }
            kind == "hpm_pulse" -> {
                most = "High-power pulsed RF emitter in L/S/C radar band (pulsed radar or HPM directed-energy class)"
                also = listOf(
                    "Bureau of Meteorology S-band weather radar (~2.8 GHz) or airport ATC surveillance radar",
                    "Marine radar or nearby high-power industrial / point-to-point pulsed link",
                )
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf(
                    "Check if you are within line-of-sight of an airport, coast/port, or BoM weather radar.",
                    "Use Track with a directional antenna: a mobile C-UAS / HPM site will peak strongly along one bearing and often co-locate with defence/tactical radios.",
                )
            }
            kind == "radar_sweep" -> {
                most = "Periodic acquisition or tracking radar sweep (L/S/C band)"
                also = listOf(
                    "Airport primary surveillance radar (L-band 1.2–1.4 GHz or S-band 2.7–2.9 GHz)",
                    "BoM weather radar or harbour / shipboard navigation radar",
                    "C-UAS / directed-energy target-acquisition radar (used to cue HPM or laser systems)",
                )
                points = 2
                confirm = listOf(
                    "Fixed airport and weather radars scan continuously from known towers; walk 100 m or check if a mobile trailer/mast/vehicle with phased-array panels is nearby.",
                )
            }
            kind == "rf_frontend_shock" -> {
                most = "Sudden transient high-power RF overload across band (pulsed HPM / EMP transient or severe front-end desense)"
                also = listOf(
                    "Very close high-power transmitter keying up (radar, broadcast, or amateur amplifier)",
                    "Broadband electrical arcing or faulty industrial RF / switching power supply",
                )
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf(
                    "Disconnect or swap to a shielded dummy load / lower gain: if the surge vanishes with the antenna off, it is real external RF energy.",
                    "Walk 50–100 m away — genuine local HPM or high-power emitters drop rapidly with distance.",
                )
            }
            kind == "cell_downgrade" -> {
                val pLow = protocol.lowercase()
                most = when {
                    "3g" in pLow && "au" in pLow -> "Cell-site simulator forcing your phone onto a fake 3G network (all Australian 3G shut down in 2024)"
                    "earfcn" in pLow -> "Rogue 4G LTE eNodeB broadcasting an Australian PLMN on an unallocated foreign frequency band"
                    "timing advance" in pLow && tier == Tier.LOUD -> "Close-range portable 4G/5G cell-site simulator (< 160 m away) capturing your phone"
                    "starvation" in pLow -> "Rogue 4G/5G cell omitting neighbor lists (SIB4/SIB5) to trap your phone on it"
                    "thrashing" in pLow -> "Cell-site simulator cycling Tracking Area Codes to force identity updates"
                    "contradiction" in pLow -> "LTE Timing Advance says the mast is far away, yet its signal arrives far too strong — consistent with an uncalibrated or spoofed SDR eNodeB"
                    "transition" in pLow -> "A stationary serving-cell change (TAC change or a strong jump to a different tower) — most often benign carrier re-homing, occasionally a nearby portable base station"
                    tier == Tier.LOUD -> "Cell-site simulator forcing your phone down to unencrypted 2G (GSM)"
                    else -> "Unexpected serving-cell behaviour while stationary"
                }
                also = if (tier == Tier.LOUD) listOf("Modem glitch or carrier engineering test base station")
                else listOf("Carrier load-balancing, indoor signal fade, or microcell/repeater handover")
                points = if (tier == Tier.LOUD) 3 else 1
                confirm = listOf(
                    "Check your phone's status bar — in Australia it should never show 2G ('E'/'G') or 3G ('H'/'H+').",
                    "Open Hunt's Cells view to inspect serving PLMN, LTE band/EARFCN, Timing Advance distance, TAC, and neighbor count.",
                    "Walk 100–200 m away: a portable vehicle/backpack simulator drops sharply compared to a fixed macro mast.",
                )
            }
            kind == "safety_ble" -> {
                most = "Public-safety radio or body camera nearby (Motorola Solutions)"
                also = listOf("Police, ambulance or fire radio with Bluetooth", "Security / transport staff radio")
                points = 1
                confirm = listOf("Signal strength rises as you get closer.")
            }
            kind == "emergency_vehicle" -> {
                most = "Police car, ambulance or fire truck nearby (lightbar/siren controller)"
                also = listOf("Tow truck, security or council vehicle with the same lighting gear", "Emergency vehicle parked at a station or home")
                points = 2
                confirm = listOf("Look for an emergency vehicle; the signal rises as it gets closer.")
            }
            kind == "fire_ble" -> {
                most = "Fire truck or rescue crew nearby (SCBA breathing apparatus, thermal camera, or appliance electronics)"
                also = listOf("Fire station / RFS depot parked appliance", "Industrial hazmat / gas-detection team using MSA or Dräger gear")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Look for an urban pumper, rural fire tanker, or rescue appliance; signal peaks as it passes.")
            }
            kind == "ambulance_ble" -> {
                most = "Ambulance or paramedic crew nearby (defibrillator, cardiac monitor, or powered stretcher)"
                also = listOf("Ambulance parked at a station or hospital bay", "Medical clinic or event first-aid unit with a defibrillator")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Look for an ambulance or paramedic response vehicle; ZOLL / Stryker / Corpuls gear beacons continuously.")
            }
            kind == "military_ble" -> {
                most = "Military or defence equipment nearby (tactical radio, helmet comms, radar, or C4ISR hardware)"
                also = listOf("Defence contractor vehicle or staging convoy", "Base perimeter or training exercise equipment")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Check for defence vehicles, convoy activity, or nearby military aviation on ADS-B.")
            }
            kind == "surveillance_hub" -> {
                most = "Surveillance hub, police station, or command-centre infrastructure (VMS, evidence dock, ANPR, or high-security access control)"
                also = listOf("Commercial security control room or government facility", "Highway traffic-intelligence sensor or mobile surveillance trailer")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Check nearby buildings, camera poles, or mobile trailers; multiple paired signals strongly indicate a station or hub.")
            }
            kind == "camera_glasses" -> {
                most = "Smart glasses with a camera (e.g. Ray-Ban / Oakley Meta)"
                also = listOf("Glasses being worn by someone near you", "Glasses charging in their case nearby")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Look for glasses with a small camera lens at the hinge; Meta glasses show a white LED while recording.")
            }
            kind == "alpr_camera" -> {
                most = "Licence-plate recognition (ALPR) camera"
                also = listOf("Camera installer's setup equipment")
                points = 2
                confirm = listOf("Look for a pole-mounted camera with a small solar panel facing the road.")
            }
            kind == "gunshot_sensor" -> {
                most = "Acoustic gunshot / audio sensor (Raven / ShotSpotter type)"
                also = listOf("Related monitoring equipment")
                points = 2
                confirm = listOf("Usually mounted high on poles; they listen for gunshots and, in some models, voices.")
            }
            kind == "camera_wifi_ap" -> {
                most = "Wi-Fi camera close by"
                also = listOf("A neighbour's or shop's camera through the wall", "Your own camera (mark it as mine)")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Walk around: the signal peaks right next to the camera.",
                    "Use Track on it, or check the network list for the same name.")
            }
            kind == "drone_wifi" -> {
                most = "Drone or drone controller Wi-Fi"
                also = listOf("A parked drone being set up", "Drone accessory (goggles / phone hotspot)")
                points = when (tier) { Tier.LOUD -> 3; Tier.NOTIFY -> 2; else -> 1 }
                confirm = listOf("Look and listen for propellers; the signal rises as you get closer.")
            }
            kind == "deauth_attack" -> {
                most = "Active Wi-Fi deauthentication / disassociation attack"
                also = listOf("Misconfigured enterprise AP kicking roaming clients (rare at burst rates)")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Check if nearby Wi-Fi devices are being repeatedly disconnected.",
                    "A sustained flood of 802.11 deauth/disassoc frames is used to force WPA handshakes or Evil Twin reconnects.")
            }
            kind == "wifi_pineapple" -> {
                most = "Rogue Wi-Fi access point / Karma / Evil Twin (Wi-Fi Pineapple class)"
                also = listOf("Multi-SSID hotel or enterprise AP (rare for one BSSID to spoof unrelated networks)")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Inspect the SSIDs sharing the same BSSID — avoid joining open or unfamiliar networks.",
                    "Use Track to see if the signal peaks near a specific person, bag, or parked car.")
            }
            kind == "ssid_spam" -> {
                most = "Wi-Fi beacon spam / SSID flood (ESP32 Marauder or Flipper Wi-Fi devboard)"
                also = listOf("Dense public venue with many virtual APs (rare with randomized/gibberish SSIDs)")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Check your phone's Wi-Fi picker for dozens of fake or nonsensical network names.")
            }
            kind == "hacking_tool" -> {
                most = "Portable RF / Wi-Fi / BLE security testing tool (Flipper Zero, Marauder, Chameleon, Pwnagotchi)"
                also = listOf("Developer test board or maker gadget nearby")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Signal strength rises as you get closer; check whether any pairing floods or Wi-Fi drops accompany it.")
            }
            kind == "cell_sim" -> {
                most = "Possible cell-site simulator / IMSI catcher anomaly"
                also = listOf("Temporary carrier test cell or misconfigured indoor femtocell")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf("Open Hunt's Cell tab to verify serving PLMN, RAT (2G/3G/4G/5G), TAC, and Cell ID.",
                    "In Australia, 2G GSM is shut down — any 2G serving cell is a strong red flag.")
            }
            kind == "follower" -> {
                most = "A Bluetooth device that has been with you in several places"
                also = listOf("Your own device you haven't marked as yours", "A companion's phone, watch or earbuds",
                    "Bus / train / car you are travelling in")
                points = if (spots >= 4) 3 else 2
                confirm = listOf("If it isn't yours or a companion's, search your bag, coat, car and wheel arches.",
                    "Use Track: the level rises as you get closer to it.", "Mark it as mine if it is yours.")
            }
            kind == "aircraft_police" -> {
                most = "Police / law-enforcement aircraft broadcasting 1090 MHz ADS-B"
                also = listOf("Police helicopter transiting the area", "Border / maritime patrol aircraft")
                points = 99
                confirm = listOf(
                    "Open the Map tab to view its live track, altitude, heading, and whether it is orbiting.",
                    "1090 MHz ADS-B is received directly off the air (unfiltered, even for LADD/blocked tail numbers).",
                )
            }
            kind == "aircraft_military" -> {
                most = "Military / Defence Force aircraft flying low or close (1090 MHz ADS-B)"
                also = listOf("Routine military training sortie, helicopter transit, or base approach", "Maritime patrol or transport flight")
                points = if (tier == Tier.LOUD) 99 else 2
                confirm = listOf(
                    "Open the Map tab to inspect callsign, ICAO hex (ADF block 7CF800–7CFFFF), altitude, and flight trail.",
                    "1090 MHz ADS-B is received passively off the air with zero internet dependency.",
                )
            }
            kind == "aircraft_orbit" -> {
                most = "Low-altitude aircraft orbiting overhead (or declaring transponder emergency)"
                also = listOf("News/traffic helicopter, aerial survey, flight training, or search-and-rescue orbit")
                points = if (tier == Tier.LOUD) 3 else 2
                confirm = listOf(
                    "Check the Map tab to see the aircraft's flight trail, altitude, callsign, and ICAO hex.",
                    "Open the Aircraft (ADS-B) scope for full continuous 1090 MHz updates.",
                )
            }
            kind == "user_label" -> {
                most = "Drone reported by you (heard)"
                points = 99
            }
            else -> most = protocol.ifEmpty { kind }
        }
        if (corroborated) { points += 1; plus += "Controller and video link seen together" }
        if (factors.any { it.startsWith("+Corroborated") }) points += 2   // two independent sensors agree
        if (spots >= 2 && kind != "tracker_burst") points += 1
        if (kind == "tracker_burst" && spots >= 2) points += if (spots == 2) 1 else 3
        if (muted) { points = 0; minus += "You marked this emitter as yours / a false alarm here" }
        var likelihood = if (points >= 99) "confirmed" else likelihoodFor(points)
        if (kind in setOf("hopping", "rx_artefact", "cell_new") || (kind == "drone_link" && points == 0 && tier == Tier.QUIET)) likelihood = "unlikely"
        var score = likelihoodScore[likelihood] ?: 20
        if (tier == Tier.QUIET) score = minOf(score, QUIET_SCORE_CAP)
        if (kind == "user_label") score = 0
        return Assessment(most, likelihood, also, plus, minus, confirm, score)
    }

    /** Attach the assessment and take its threat score (tiers stay as detected). */
    fun apply(f: Finding) {
        val a = assess(f.kind, f.tier, f.freqMHz, f.protocol, f.deviceId, f.detail, f.threatFactors)
        f.assessment = a
        f.threatScore = a.threatScore
        f.threatLevel = threatLevelFromScore(a.threatScore)
    }
}
