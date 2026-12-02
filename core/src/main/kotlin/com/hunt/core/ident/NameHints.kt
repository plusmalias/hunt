package com.hunt.core.ident

/**
 * Weak kind hints from advertised names, SSIDs and registered company names. Names and
 * SSIDs are user-settable and spoofable, so these rank below any payload evidence. Order
 * matters: more specific tokens (e.g. "galaxy buds") are checked before broad ones ("galaxy").
 */
internal object NameHints {

    private val BLE_TOKENS: List<Pair<DeviceKind, List<String>>> = listOf(
        DeviceKind.DRONE to listOf(
            "dji", "agras", "mavic", "skydio", "autel", "anafi", "hoverair", "potensic", "fimi", "yuneec", "betafpv",
            "walksnail", "hdzero", "expresslrs", "herelink", "cubepilot", "siyi", "brinc", "swellpro", "wingtra",
            "xag-", "xag_", "drone",
        ),
        DeviceKind.MILITARY to listOf(
            "codan", "barrett", "silvus", "trellisware", "l3harris", "anduril", "droneshield", "rfpatrol", "dronegun",
            "kord defence", "thales", "invisio", "ops-core", "mildef",
        ),
        DeviceKind.SURVEILLANCE_HUB to listOf(
            "axon-dock", "axon dock", "genetec", "streamvault", "xprotect", "milestone", "gallagher-cmd", "integriti",
            "addinsight", "bliptrack", "cellebrite", "graykey", "liveview", "lvt-", "skywatch", "avigilon",
        ),
        DeviceKind.EMERGENCY to listOf(
            "zoll", "xseries", "propaq", "lifepak", "power-pro", "powerpro", "corpuls", "laerdal", "weinmann",
            "medumat", "meducore", "msa g1", "msa m1", "msa lunar", "altair", "draeger", "dräger", "scott sight",
            "rosenbauer", "bullard", "holmatro", "whelen", "cencom", "hazard_sys", "federal signal",
        ),
        DeviceKind.CAMERA_IOT to listOf(
            "plaud", "notepin", "insta360", "gopro", "blackvue", "thinkware", "viofo", "70mai", "ddpai", "redtiger",
            "vantrue", "gardepro", "tactacam", "spypoint", "reolink", "hikvision", "ezviz", "imou", "v380", "lookcam",
            "hdwificam", "boblov", "lawmate", "ray-ban meta", "spectacles", "rokid", "rayneo", "solos airgo",
        ),
        DeviceKind.TRACKER to listOf(
            "airtag", "smarttag", "chipolo", "tile ", "pebblebee", "smarttrack", "mitag", "atuvos", "seinxon",
            "airbolt", "jiobit", "tractive", "tracki", "invoxia", "monimoto",
        ),
        DeviceKind.AUDIO to listOf(
            "airpods", "buds", "beats", "jbl", "bose", "wh-1000", "wf-1000", "wh-", "wf-", "headphone", "headset",
            "earbud", "speaker", "soundbar", "sonos", "jabra", "sennheiser", "marshall", "soundcore", "skullcandy",
            "beoplay", "audio", "boombox",
        ),
        DeviceKind.WEARABLE to listOf(
            "watch", "fitbit", "garmin", "forerunner", "fenix", "venu", "amazfit", "mi band", "smart band", "whoop",
            "oura", "polar", "suunto", "charge 5", "charge 6", "versa", "inspire",
        ),
        DeviceKind.HEALTH to listOf(
            "scale", "oximeter", "thermometer", "glucose", "libre", "dexcom", "omron", "withings", "hrm",
            "cpap", "resmed", "airsense", "airmini", "cochlear", "phonak", "oticon", "resound", "signia",
            "starkey", "omnipod", "tandem", "medtronic", "accu-chek", "beurer",
        ),
        DeviceKind.LOCK to listOf(
            "smart lock", "deadbolt", "padlock", "door lock", "lockwood", "schlage", "yale", "august", "nuki", "salto", "dormakaba",
            "gallagher", "inner range", "myq", "igloohome", "tedee",
            "vaultek", "lifepod", "securam", "prologic", "safelogic", "lockdown", "gunnebo", "chubbsafe",
            "hornady", "safeelert", "safelert", "sentrysafe", "ttlock", "sentrilock", "supra", "keysafe",
            "keycafe", "southco", "abus", "danalock", "spika safe", "lokaway", "guardall", "awesafe",
            "rpnb", "billconch", "onnais", "smart safe", "gun safe", "lockbox",
        ),
        DeviceKind.ENERGY to listOf(
            "redarc", "redvision", "bmpro", "victron", "smartshunt", "smartsolar", "mppt", "renogy", "ecoflow",
            "bluetti", "powerpal", "clipsal", "wiser", "fronius", "sungrow", "goodwe", "enphase", "wallbox",
            "chargepoint", "jbd-", "daly", "jk-bms", "enerdrive", "itechworld", "kickass", "projecta",
            "zappi", "myenergi", "evnex", "kempower", "tritium", "evbox", "zaptec", "growatt", "solis",
            "foxess", "alphaess", "sigenergy", "powerwall", "teslawallconnector",
        ),
        DeviceKind.TOOL to listOf(
            "milwaukee", "one-key", "dewalt", "makita", "ryobi", "hilti", "metabo", "stihl", "husqvarna",
            "fluke", "testo", "minelab", "disto", "pinecil", "festool", "reekon", "shaper origin",
        ),
        DeviceKind.AGRICULTURE to listOf(
            "john deere", "starfire", "jdlink", "case ih", "new holland", "agco", "fendt", "claas", "kubota",
            "trimble", "topcon", "ag leader", "swarmfarm", "datamars", "tru-test", "allflex", "ceres tag",
            "moovement", "halter", "farmbot", "observant", "netafim", "rubicon", "teejet", "valley irr", "zimmatic",
        ),
        DeviceKind.MARINE to listOf(
            "raymarine", "simrad", "lowrance", "navico", "furuno", "humminbird", "minn kota", "i-pilot",
            "power-pole", "powerpole", "fusion ", "vesselview", "mercury marine", "yamaha marine", "volvo penta",
            "yanmar", "seakeeper", "zipwake", "czone", "bep marine", "maretron", "actisense", "digital yacht",
            "vesper marine", "em-trak", "ocean signal", "gme ", "xrs-", "standard horizon", "torqeedo", "epropulsion",
        ),
        DeviceKind.ENVIRONMENT to listOf(
            "campbell", "xylem", "hydromet", "vaisala", "weatherlink", "vantage pro", "hobo ", "onset",
            "in-situ", "solinst", "environdata", "greenspan", "sentek", "aquacheck", "wildeye", "goanna",
            "ecowitt", "weatherflow", "tempest", "netatmo", "airthings", "aranet", "ruuvi", "blue maestro",
        ),
        DeviceKind.INFRASTRUCTURE to listOf(
            "caterpillar", "komatsu", "liebherr", "sandvik", "epiroc", "hexagon", "wabtec", "alstom",
            "daktronics", "ver-mac", "wanco", "bartco", "aldridge", "econolite", "swarco", "yunex", "braums",
            "ergon", "energex", "wavetronix", "iteris",
        ),
        DeviceKind.RETAIL_POS to listOf(
            "square reader", "verifone", "ingenico", "tyro", "zeller", "sunmi", "star micronics", "bixolon",
            "solum", "vusion", "invue", "bbpos", "wisepad", "chipper", "stripe reader", "sumup", "zettle",
            "adyen", "nayax", "tomra", "sensormatic", "checkpoint", "nedap", "impinj", "skidata", "inugo",
            "socket s7", "kdc200", "kdc280", "kdc350",
        ),
        DeviceKind.INPUT to listOf(
            "keyboard", "mouse", "mx master", "mx keys", "controller", "gamepad", "joy-con", "dualsense", "dualshock", "remote",
        ),
        DeviceKind.COMPUTER to listOf("macbook", "imac", "mac mini", "mac studio", "desktop-", "laptop-", "thinkpad", "chromebook"),
        DeviceKind.TV_MEDIA to listOf(
            "[tv]", "tv ", " tv", "bravia", "roku", "chromecast", "fire tv", "firetv", "apple tv", "shield", "xbox",
            "playstation", "ps5", "ps4", "webos", "hisense", "projector",
        ),
        DeviceKind.VEHICLE to listOf(
            "tesla", "model 3", "model y", "my car", "carplay", "toyota", "mazda", "ford", "holden", "hyundai", "kia ",
            "subaru", "nissan", "mitsubishi", "honda", "volkswagen", "vw ", "bmw", "audi", "mercedes", "isuzu",
            "hilux", "ranger", "byd", "ldv", "obdii", "obd2", "elm327", "elecbrakes", "dometic", "cfx3", "cfx5",
            "arb zero", "arb linx", "engel ", "brass monkey", "mycoolman", "neuron", "segway", "ninebot",
        ),
        DeviceKind.SMART_HOME to listOf(
            "hue", "lifx", "nanoleaf", "govee", "tuya", "smart plug", "bulb", "lamp", "light", "echo", "alexa",
            "nest", "ecobee", "tado", "switchbot", "yeelight", "tapo", "kasa", "shelly", "sonoff", "esp32", "esp_",
            "tasmota", "printer", "roomba", "roborock", "ecovacs", "dreame", "narwal", "bissell", "shark", "thermostat",
            "sensor", "daikin", "breville", "miele", "electrolux", "westinghouse", "whirlpool", "fisher & paykel",
            "haier", "liebherr", "thermomix", "nespresso", "jura", "weber", "igrill", "meater", "inkbird", "anova",
            "rinnai", "rheem", "midea", "gree", "aqara", "lutron", "somfy", "hunter douglas", "velux", "holman",
            "rachio", "maytronics", "dolphin", "hayward", "litter-robot", "petsafe", "snoo", "hatch rest",
            "eight sleep", "sleep number", "toto ", "kohler", "cricut", "bambu", "prusa",
        ),
        DeviceKind.BEACON to listOf("beacon", "estimote", "kontakt"),
        DeviceKind.PHONE to listOf(
            "iphone", "ipad", "galaxy", "pixel", "oneplus", "redmi", "xiaomi", "oppo", "vivo", "moto ", "nokia", "phone",
        ),
    )

    fun ble(name: String): Fingerprint? = match(name)?.let { (kind, token) ->
        Fingerprint(kind, evidence = "advertised name contains \"$token\"")
    }

    private val WIFI_TOKENS: List<Pair<DeviceKind, List<String>>> = listOf(
        DeviceKind.DRONE to listOf(
            "dji-", "agras", "mavic", "phantom", "tello-", "spark-", "anafi", "autel", "skydio", "fimi", "holystone",
            "potensic", "hoverair", "yuneec", "sjrc", "ruko", "bwine", "betafpv", "walksnail", "hdzero", "herelink",
            "cubepilot", "siyi", "brinc", "swellpro", "wingtra", "xag-", "xag_", "drone",
        ),
        DeviceKind.MILITARY to listOf(
            "codan", "barrett", "silvus", "trellisware", "l3harris", "anduril", "droneshield", "rfpatrol", "dronegun",
        ),
        DeviceKind.SURVEILLANCE_HUB to listOf(
            "genetec", "streamvault", "xprotect", "milestone", "gallagher", "integriti", "innerrange", "addinsight",
            "bliptrack", "axon-dock", "liveview", "lvt-", "skywatch", "avigilon", "cellebrite",
        ),
        DeviceKind.EMERGENCY to listOf(
            "rosenbauer", "zoll", "xseries", "lifepak", "corpuls", "power-pro", "msa-", "draeger", "scott-sight",
        ),
        DeviceKind.AGRICULTURE to listOf(
            "johndeere", "john deere", "starfire", "jdlink", "caseih", "newholland", "agco", "fendt", "claas",
            "kubota", "trimble", "topcon", "agleader", "swarmfarm", "datamars", "tru-test", "farmbot", "observant",
            "netafim", "rubicon", "teejet", "zimmatic",
        ),
        DeviceKind.MARINE to listOf(
            "raymarine", "simrad", "lowrance", "navico", "furuno", "humminbird", "minnkota", "power-pole",
            "powerpole", "vesselview", "fusion-", "seakeeper", "czone", "maretron", "actisense", "digitalyacht",
            "vesper", "em-trak", "starlink-marine", "kvh-", "intellian", "yanmar",
        ),
        DeviceKind.ENVIRONMENT to listOf(
            "campbell", "xylem", "hydromet", "vaisala", "weatherlink", "davis-", "hobo-", "onset", "in-situ",
            "solinst", "environdata", "greenspan", "sentek", "aquacheck", "wildeye", "goanna", "ecowitt",
            "weatherflow", "tempest", "netatmo",
        ),
        DeviceKind.INFRASTRUCTURE to listOf(
            "caterpillar", "komatsu", "liebherr", "sandvik", "epiroc", "hexagon", "wabtec", "alstom",
            "daktronics", "ver-mac", "wanco", "bartco", "aldridge", "econolite", "swarco", "yunex", "braums",
            "ergon", "energex", "wavetronix", "iteris",
        ),
        DeviceKind.CAMERA_IOT to listOf(
            "ipcam", "wificam", "spycam", "v380", "lookcam", "hdwificam", "iwfcam", "tinycam", "littlestars",
            "blackvue", "thinkware", "viofo", "nextbase", "70mai", "ddpai", "redtiger", "vantrue",
            "tactacam", "spypoint", "gardepro", "reolink", "ezviz", "imou", "hikvision", "dahua", "insta360", "gopro",
        ),
        DeviceKind.HOTSPOT to listOf(
            "iphone", "ipad", "androidap", "android ap", "galaxy", "pixel", "oneplus", "redmi", "oppo", "vivo",
            "huawei", "'s phone", "hotspot", "mobile wifi", "mifi",
        ),
        DeviceKind.LOCK to listOf(
            "vaultek", "lifepod", "securam", "safelogic", "prologic", "lockdown", "gunnebo", "chubbsafe",
            "hornady", "safeelert", "safelert", "sentrysafe", "smart safe", "gun safe", "ttlock",
            "yale_lock", "schlage", "nuki", "salto", "dormakaba", "myq-", "merlin-", "igloohome",
        ),
        DeviceKind.ENERGY to listOf(
            "fronius", "sungrow", "goodwe", "solaredge", "enphase", "sma-", "growatt", "solis-", "foxess",
            "alphaess", "sigenergy", "sigenstor", "powerwall", "teslawallconnector", "wallbox", "zappi",
            "myenergi", "evnex", "kempower", "tritium", "evbox", "chargepoint", "victron", "redarc", "bmpro",
            "ecoflow", "bluetti", "renogy", "solar",
        ),
        DeviceKind.RETAIL_POS to listOf(
            "vusion", "solum", "hanshow", "pricer", "verifone", "ingenico", "tyro", "zeller", "square",
            "bbpos", "nayax", "tomra", "sensormatic", "checkpoint", "skidata", "inugo", "clover",
        ),
        DeviceKind.VEHICLE to listOf(
            "tesla", "carplay", "android auto", "toyota", "mazda", "ford", "holden", "hyundai", "kia", "subaru",
            "nissan", "mitsubishi", "honda", "vw_", "volkswagen", "bmw", "audi", "mercedes", "isuzu", "my car",
            "dometic", "cfx3", "cfx5", "elecbrakes",
        ),
        DeviceKind.TV_MEDIA to listOf(
            "chromecast", "roku", "firetv", "fire tv", "[tv]", "bravia", "samsung tv", "lg_tv", "lgwebostv", "webos",
            "xbox", "playstation", "hisense", "tcl", "projector", "brightsign",
        ),
        DeviceKind.SMART_HOME to listOf(
            "esp_", "esp-", "esp32", "tasmota", "shelly", "sonoff", "tuya", "smartlife", "smart life", "hue", "nest",
            "echo", "hp-print", "print", "epson", "canon", "brother", "tapo", "kasa", "meross", "wemo", "myq",
            "dyson", "ecovacs", "roborock", "roomba", "irobot", "dreame", "narwal", "shark", "daikin", "rinnai",
            "rheem", "midea", "gree", "miele", "electrolux", "whirlpool", "haier", "thermomix", "weber", "traeger",
            "fridge", "washer", "dishwasher", "oven", "aircon", "airfryer", "purifier", "humidifier", "sprinkler",
            "pool", "litter-robot", "cricut", "bambu", "prusa", "eightsleep", "actronair", "airtouch", "myair",
            "astralpool", "pentair", "rainbird", "b-hyve",
        ),
    )

    /** Word-boundary guarded substring match for short all-letter tokens (<= 4 chars) to stop "kia"/"Nokia", "ford"/"Oxford", "gree"/"Green". */
    private fun containsToken(lower: String, token: String): Boolean {
        val guard = token.length <= 4 && token.all { it.isLetter() }
        var idx = lower.indexOf(token)
        while (idx >= 0) {
            if (!guard) return true
            val beforeOk = idx == 0 || !lower[idx - 1].isLetter()
            val afterIdx = idx + token.length
            val afterOk = afterIdx == lower.length || !lower[afterIdx].isLetter()
            if (beforeOk && afterOk) return true
            idx = lower.indexOf(token, idx + 1)
        }
        return false
    }

    /** Wi-Fi SSID hints; [locallyAdministered] BSSIDs are typical of phone hotspots. */
    fun wifi(ssid: String, locallyAdministered: Boolean): Fingerprint? {
        val lower = ssid.lowercase()
        for ((kind, tokens) in WIFI_TOKENS) {
            val token = tokens.firstOrNull { containsToken(lower, it) } ?: continue
            return Fingerprint(kind, evidence = "SSID contains \"$token\"")
        }
        if (locallyAdministered && "'s " in lower) {
            return Fingerprint(DeviceKind.HOTSPOT, evidence = "personal SSID on a randomised BSSID")
        }
        return null
    }

    private val COMPANY_TOKENS: List<Pair<DeviceKind, List<String>>> = listOf(
        DeviceKind.DRONE to listOf("skydio", "autel robotics", "yuneec", "zero zero", "freefly", "zipline", "uavionix", "holy stone", "powervision", "teal drones", "shield ai", "prox dynamics", "mobilicom", "xag", "cubepilot", "iflight", "futaba"),
        DeviceKind.MILITARY to listOf(
            "bae systems", "boeing defence", "boeing defense", "lockheed martin", "northrop grumman", "raytheon",
            "general dynamics", "thales", "rafael", "rheinmetall", "hensoldt", "mbda", "diehl", "aselsan",
            "kongsberg defence", "drs tactical", "ultra electronics", "trellisware", "crfs", "plath", "ticom geomatics",
            "caci", "rinicom", "amesys", "cogent defence", "intracom defense", "klas", "pacstar", "invisio",
            "gentex", "codan", "barrett communications", "qinetiq", "patria", "kratos", "cubic defense", "bittium",
            "us army", "naval warfare", "ministry of defense", "rohde & schwarz", "domo tactical", "d-fend",
            "weibel scientific", "simrad optronics", "electro-optical imaging", "broadcast microwave",
            "ophir optronics", "southwest microwave", "tadiran microwave", "trak microwave",
            "droneshield", "echodyne", "kord defence", "sensear", "anduril",
        ),
        DeviceKind.SURVEILLANCE_HUB to listOf(
            "genetec", "milestone", "gallagher group", "inner range", "s2 security", "lenel", "cellebrite",
            "indigovision", "geovision", "integrated control technology", "i-pro co", "watchguard video",
            "redflex", "gatsometer", "sensys traffic", "jenoptik", "kapsch", "q-free", "transcore", "neology",
        ),
        DeviceKind.EMERGENCY to listOf(
            "zoll", "stryker", "physio-control", "corpuls", "laerdal", "weinmann", "msa auer", "msa innovation",
            "draeger", "dräger", "rosenbauer", "sig sauer", "leupold", "steiner-optik", "surefire", "mantis tech",
            "yardarm", "tactica defense", "ipg laser", "epirus", "genasys", "lrad",
        ),
        DeviceKind.CAMERA_IOT to listOf(
            "hikvision", "dahua", "ezviz", "huacheng", "microimage", "reolink", "verkada", "rhombus", "avigilon",
            "hanwha", "vivotek", "mobotix", "swann", "amcrest", "lorex", "arlo", "blink by amazon", "wyze",
            "xiaoyi", "70mai", "thinkware", "pittasoft", "arashi vision", "gopro", "tkh security", "suntek",
            "reecam", "iray tech", "plaud", "luxottica", "essilor", "humane", "alarm.com", "simplisafe", "nanit", "owlet",
        ),
        DeviceKind.TRACKER to listOf("tile, inc", "chipolo", "pebblebee", "invoxia", "3si security", "senops", "barking labs", "whistle labs", "alcohol monitoring", "airbolt"),
        DeviceKind.WEARABLE to listOf("garmin", "fitbit", "polar electro", "suunto", "huami", "whoop", "oura", "zepp", "amazfit"),
        DeviceKind.HEALTH to listOf(
            "omron", "withings", "dexcom", "abbott", "medtronic", "roche", "insulet", "oticon", "phonak", "sonova",
            "widex", "resmed", "cochlear", "gn hearing", "fisher & paykel healthcare", "starkey", "demant",
            "sivantos", "ws audiology", "beurer", "masimo", "tandem diabetes", "adherium",
        ),
        DeviceKind.AUDIO to listOf(
            "bose", "sennheiser", "harman", "jabra", "gn audio", "bang & olufsen", "skullcandy",
            "sonos", "plantronics", "polycom", "shure", "audio-technica", "beats", "freedman electronics", "rode",
        ),
        DeviceKind.LOCK to listOf(
            "yale", "assa abloy", "august home", "allegion", "schlage", "salto", "dormakaba", "gallagher",
            "inner range", "hid global", "paxton access", "chamberlain", "master lock", "legic", "nuki",
            "gunnebo", "chubb", "sciener", "sentrilock", "keysafe", "keycafe", "southco", "abus", "samsung sds",
            "poly-control", "evva", "iseo", "miwa lock", "mul-t-lock", "swedlock", "waferlock", "parakey",
            "overhead door", "candy house", "secom",
        ),
        DeviceKind.ENERGY to listOf(
            "redarc", "setec", "bmpro", "victron", "clipsal", "schneider electric", "fronius", "sma solar",
            "enphase", "sungrow", "goodwe", "solaredge", "ctek", "itron", "edmi", "landis+gyr", "easee", "keba",
            "alfen", "wallbox", "myenergi", "kempower", "evbox", "tritium", "growatt", "ginlong", "sigenergy",
            "dragonfly energy", "eaton",
        ),
        DeviceKind.TOOL to listOf(
            "milwaukee", "techtronic", "stanley black & decker", "makita", "hilti", "metabo", "stihl",
            "husqvarna", "fluke", "testo", "snap-on", "minelab", "festool", "tooltechnic", "wuerth", "reekon", "shaper tools",
        ),
        DeviceKind.AGRICULTURE to listOf(
            "john deere", "deere &", "agco", "kubota", "trimble", "topcon", "leica geosystems", "ag leader",
            "datamars", "tru-test", "netafim", "toro company", "swarmfarm", "lindsay",
        ),
        DeviceKind.MARINE to listOf(
            "johnson outdoors", "minnkota", "raymarine", "navico", "lowrance", "simrad as", "furuno",
            "mercury marine", "yanmar", "bep marine", "seakeeper", "veratron", "koden", "japan radio",
            "jrc mobility", "gme standard", "kvh industries", "intellian", "icom inc", "yaesu musen",
        ),
        DeviceKind.ENVIRONMENT to listOf(
            "campbell scientific", "xylem water", "onset computer", "vaisala", "davis instruments", "environdata",
        ),
        DeviceKind.INFRASTRUCTURE to listOf(
            "caterpillar", "komatsu", "hitachi industrial", "liebherr", "sandvik", "epiroc", "hexagon",
            "modular mining", "wabtec", "alstom", "daktronics", "econolite", "wavetronix", "iteris",
            "tagmaster", "efkon", "vanguard networks",
        ),
        DeviceKind.RETAIL_POS to listOf(
            "square, inc", "square inc", "verifone", "ingenico", "pax computer", "castles technology", "sunmi",
            "zebra technologies", "datalogic", "star micronics", "bixolon", "vusiongroup", "solum", "pricer", "hanshow",
            "invue", "bbpos", "paypal", "clover network", "socket mobile", "crane payment", "coca-cola", "tomra",
            "glory, ltd", "ncr corporation", "diebold nixdorf", "elo touch", "posiflex", "sensormatic",
            "checkpoint systems", "nedap", "impinj", "skidata", "scheidt & bachmann", "inugo", "caen rfid",
        ),
        DeviceKind.VEHICLE to listOf(
            "tesla", "toyota", "ford motor", "general motors", "bmw", "volkswagen", "hyundai", "kia motor", "kia corp", "mercedes",
            "daimler", "honda", "nissan", "mazda", "volvo car", "subaru", "porsche", "audi ag", "stellantis", "byd",
            "dometic", "peugeot", "renault", "skoda", "ferrari", "nio usa", "daihatsu", "triumph", "piaggio",
            "trek bicycle", "canyon bicycles", "cowboy", "vanmoof", "brompton",
        ),
        DeviceKind.INPUT to listOf("logitech", "razer", "8bitdo"),
        DeviceKind.SMART_HOME to listOf(
            "signify", "philips lighting", "nanoleaf", "lifx", "tuya", "ecobee", "wyze", "govee", "switchbot",
            "espressif", "nordic semiconductor", "silicon laboratories", "telink", "realtek", "beken",
            "bouffalo", "amazon", "ikea", "irobot", "roborock", "ecovacs", "dreame", "dyson", "daikin", "breville",
            "somfy", "miele", "electrolux", "whirlpool", "fisher & paykel", "haier", "liebherr", "sharkninja",
            "vorwerk", "nespresso", "jura", "weber-stephen", "apption", "anova", "rinnai", "rheem", "midea", "gree electric",
            "resideo", "iqair", "blueair", "molekule", "lumi united", "woan technology", "shelly", "lutron", "leviton",
            "hunter douglas", "rollease", "dooya", "velux", "osram", "ledvance", "sengled", "casambi", "crestron",
            "savant", "holman", "rachio", "hunter industries", "maytronics", "hayward", "automated pet care",
            "radio systems", "happiest baby", "hatch baby", "eight sleep", "sleep number", "tempur", "linak",
            "dewertokin", "toto ltd", "kohler", "delta faucet", "cricut", "prusa", "bambu lab",
        ),
        DeviceKind.TV_MEDIA to listOf("roku", "nintendo", "sony interactive"),
    )

    /** Kind from a registered company name — used only when nothing better is advertised. */
    fun company(company: String): Fingerprint? {
        val lower = company.lowercase()
        for ((kind, tokens) in COMPANY_TOKENS) {
            if (tokens.any { containsToken(lower, it) }) return Fingerprint(kind, evidence = "manufacturer $company")
        }
        return null
    }

    private fun match(name: String): Pair<DeviceKind, String>? {
        val lower = name.lowercase()
        for ((kind, tokens) in BLE_TOKENS) {
            tokens.firstOrNull { containsToken(lower, it) }?.let { return kind to it }
        }
        return null
    }
}
