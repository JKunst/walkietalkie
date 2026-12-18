// Fietskar BLE-test voor ESP32-S3 (Arduino-ESP32 core 3.x)
// - stuurt elke seconde een hartslag (uint32 teller)
// - BOOT-knop (GPIO0) = kinderknop, stuurt event 1
// - ontvangt [modus, kinderknopAan] van de telefoon en toont dat op de RGB-led
//   blauw knipperen = niet verbonden, uit = mic uit, groen = luisteren,
//   fel groen = continu, rood vleugje = kinderknop uit

#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLE2902.h>

#define SVC_UUID "7a3f0001-4c6b-4e2a-9b1d-2f0c1a5e9d01"
#define HB_UUID  "7a3f0002-4c6b-4e2a-9b1d-2f0c1a5e9d01"
#define EVT_UUID "7a3f0003-4c6b-4e2a-9b1d-2f0c1a5e9d01"
#define CMD_UUID "7a3f0004-4c6b-4e2a-9b1d-2f0c1a5e9d01"

const int BTN_PIN = 0;               // BOOT-knop; later de arcadeknop
const uint32_t BTN_COOLDOWN = 2000;  // ms, tegen spammen

BLECharacteristic *hbChar, *evtChar;
volatile bool connected = false;
volatile uint8_t mode = 0;           // 0 uit, 1 luisteren, 2 continu
volatile bool kidEnabled = true;
uint32_t hb = 0;

void setLed(uint8_t r, uint8_t g, uint8_t b) {
#ifdef RGB_BUILTIN
  rgbLedWrite(RGB_BUILTIN, r, g, b);
#endif
}

class ServerCB : public BLEServerCallbacks {
  void onConnect(BLEServer *s) override {
    connected = true;
    Serial.println("verbonden");
  }
  void onDisconnect(BLEServer *s) override {
    connected = false;
    Serial.println("verbinding weg, opnieuw adverteren");
    BLEDevice::startAdvertising();
  }
};

class CmdCB : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic *c) override {
    auto v = c->getValue();
    if (v.length() >= 2) {
      mode = (uint8_t)v[0];
      kidEnabled = v[1] != 0;
      Serial.printf("cmd: modus %d, kinderknop %s\n", mode, kidEnabled ? "aan" : "uit");
    }
  }
};

void setup() {
  Serial.begin(115200);
  pinMode(BTN_PIN, INPUT_PULLUP);

  BLEDevice::init("Fietskar");
  BLEServer *server = BLEDevice::createServer();
  server->setCallbacks(new ServerCB());
  BLEService *svc = server->createService(SVC_UUID);

  hbChar = svc->createCharacteristic(HB_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  hbChar->addDescriptor(new BLE2902());
  evtChar = svc->createCharacteristic(EVT_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  evtChar->addDescriptor(new BLE2902());
  BLECharacteristic *cmd = svc->createCharacteristic(
      CMD_UUID, BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR);
  cmd->setCallbacks(new CmdCB());

  svc->start();
  BLEAdvertising *adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(SVC_UUID);
  BLEDevice::startAdvertising();
  Serial.println("adverteert als Fietskar");
}

void loop() {
  static uint32_t lastHb = 0, lastBtn = 0, lastBlink = 0;
  static bool blink = false, prevBtn = HIGH;
  uint32_t now = millis();

  // hartslag
  if (connected && now - lastHb >= 1000) {
    lastHb = now;
    hb++;
    hbChar->setValue((uint8_t *)&hb, 4);
    hbChar->notify();
  }

  // kinderknop (flank + cooldown)
  bool btn = digitalRead(BTN_PIN);
  if (prevBtn == HIGH && btn == LOW && now - lastBtn > BTN_COOLDOWN) {
    lastBtn = now;
    if (connected && kidEnabled) {
      uint8_t e = 1;
      evtChar->setValue(&e, 1);
      evtChar->notify();
      Serial.println("kinderknop -> event");
    } else {
      Serial.println("kinderknop genegeerd");
    }
  }
  prevBtn = btn;

  // led
  if (!connected) {
    if (now - lastBlink > 500) { lastBlink = now; blink = !blink; setLed(0, 0, blink ? 30 : 0); }
  } else {
    uint8_t r = kidEnabled ? 0 : 15;
    uint8_t g = mode == 0 ? 0 : (mode == 1 ? 25 : 80);
    setLed(r, g, 0);
  }

  delay(10);
}
