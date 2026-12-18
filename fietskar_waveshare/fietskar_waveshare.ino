// Fietskar - Waveshare ESP32-S3-CAM-OVxxxx (Arduino-ESP32 core 3.x, board: "ESP32S3 Dev Module",
//            Flash 16MB, PSRAM: OPI PSRAM, USB CDC On Boot: Enabled)
// - twee microfoons via ES7210 (I2C 7/8, I2S 10-14), 16 kHz, links+rechts gemiddeld
// - IMA ADPCM 4-bit, pakketjes van 20 ms over BLE (165 bytes, MTU 247 nodig)
// - stuurt geluid als de app "luisteren" aanzet, of KID_TALK_MS na een druk op de kinderknop
// - kinderknop: BOOT-knop op het bordje (later een eigen knop op KID_PIN)
// - es7210.cpp / es7210.h / es7210_reg.h komen uit Waveshare's voorbeeld 06_esp_sr

#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLE2902.h>
#include <ESP_I2S.h>
#include <Wire.h>
#include "es7210.h"

#define SVC_UUID "7a3f0001-4c6b-4e2a-9b1d-2f0c1a5e9d01"
#define HB_UUID  "7a3f0002-4c6b-4e2a-9b1d-2f0c1a5e9d01"
#define EVT_UUID "7a3f0003-4c6b-4e2a-9b1d-2f0c1a5e9d01"
#define CMD_UUID "7a3f0004-4c6b-4e2a-9b1d-2f0c1a5e9d01"
#define AUD_UUID "7a3f0005-4c6b-4e2a-9b1d-2f0c1a5e9d01"

// ---- instellingen ----
const int KID_PIN = -1;              // eigen kinderknop naar GND; -1 = geen (vrije pin nog uitzoeken)
const int BOOT_BTN = 0;              // BOOT-knop op het bordje
const int LED_PIN = -1;              // user-led zit niet op een bekende GPIO; status staat in de seriële monitor
const uint32_t BTN_COOLDOWN = 2000;  // ms tussen twee kinderknop-drukken
const uint32_t KID_TALK_MS = 10000;  // zo lang gaat de mic open na een druk
const float MIC_GAIN = 1.0f;         // extra digitale versterking; de ES7210 versterkt al 30 dB
// ES7210 / I2S pinnen (uit Waveshare 06_esp_sr)
#define I2S_PIN_MCK 10
#define I2S_PIN_BCK 11
#define I2S_PIN_WS 12
#define I2S_PIN_DIN 13
#define I2S_PIN_DOUT 14
#define I2C_PIN_SDA 8
#define I2C_PIN_SCL 7
#define ES7210_ADDR 0x40

const int RATE = 16000;
const int FRAME = 320;               // 20 ms
const int PKT_LEN = 5 + FRAME / 2;   // seq(2) + predictor(2) + index(1) + 160 bytes ADPCM

I2SClass i2s;
BLECharacteristic *hbChar, *evtChar, *audChar;
volatile bool connected = false;
volatile uint8_t mode = 0;           // 0 uit, 1 luisteren
volatile bool kidEnabled = true;
uint32_t hb = 0;
uint32_t kidTalkUntil = 0;

int16_t pcm[FRAME];
int16_t stereo[FRAME * 2];
es7210_dev_handle_t es7210 = NULL;

// diagnose: niveaus per seconde, en testtoon (typ 't' in de seriële monitor)
bool testTone = false;
float tonePhase = 0;
int32_t rawPeak = 0, outPeak = 0;
double rawSum = 0; uint32_t rawCount = 0;
uint8_t pkt[PKT_LEN];

// ---- IMA ADPCM ----
static const int8_t IDX[16] = {-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8};
static const int16_t STEP[89] = {
  7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
  50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230,
  253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963,
  1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327,
  3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442,
  11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767};

int encPred = 0, encIndex = 0;
uint16_t seq = 0;

uint8_t encodeSample(int sample) {
  int step = STEP[encIndex];
  int diff = sample - encPred;
  uint8_t code = 0;
  if (diff < 0) { code = 8; diff = -diff; }
  int vpdiff = step >> 3;
  if (diff >= step) { code |= 4; diff -= step; vpdiff += step; }
  step >>= 1;
  if (diff >= step) { code |= 2; diff -= step; vpdiff += step; }
  step >>= 1;
  if (diff >= step) { code |= 1; vpdiff += step; }
  encPred += (code & 8) ? -vpdiff : vpdiff;
  if (encPred > 32767) encPred = 32767;
  if (encPred < -32768) encPred = -32768;
  encIndex += IDX[code];
  if (encIndex < 0) encIndex = 0;
  if (encIndex > 88) encIndex = 88;
  return code;
}

void buildPacket() {
  pkt[0] = seq & 0xff; pkt[1] = seq >> 8; seq++;
  pkt[2] = encPred & 0xff; pkt[3] = (encPred >> 8) & 0xff;   // toestand aan begin van het pakket
  pkt[4] = encIndex;
  for (int i = 0; i < FRAME; i += 2) {
    uint8_t lo = encodeSample(pcm[i]);
    uint8_t hi = encodeSample(pcm[i + 1]);
    pkt[5 + i / 2] = lo | (hi << 4);
  }
}

// ---- microfoon: 20 ms lezen, DC eruit, versterken ----
float xPrev = 0, yPrev = 0;
bool readMic() {
  size_t got = i2s.readBytes((char *)stereo, sizeof(stereo));
  if (got != sizeof(stereo)) return false;
  for (int i = 0; i < FRAME * 2; i++) {
    int32_t a = abs((int32_t)stereo[i]);
    if (a > rawPeak) rawPeak = a;
  }
  if (testTone) {
    for (int i = 0; i < FRAME; i++) {
      pcm[i] = (int16_t)(8000.0f * sinf(tonePhase));
      tonePhase += 2.0f * PI * 440.0f / RATE;
      if (tonePhase > 2.0f * PI) tonePhase -= 2.0f * PI;
    }
    outPeak = 8000;
    return true;
  }
  for (int i = 0; i < FRAME; i++) {
    float x = 0.5f * ((float)stereo[2 * i] + (float)stereo[2 * i + 1]);   // twee mics gemiddeld
    float y = x - xPrev + 0.995f * yPrev;   // hoogdoorlaatfilter tegen DC
    xPrev = x; yPrev = y;
    float v = y * MIC_GAIN;
    if (v > 32767) v = 32767;
    if (v < -32768) v = -32768;
    pcm[i] = (int16_t)v;
    int32_t a = abs((int32_t)pcm[i]);
    if (a > outPeak) outPeak = a;
  }
  return true;
}

// ---- BLE ----
class ServerCB : public BLEServerCallbacks {
  void onConnect(BLEServer *s) override { connected = true; Serial.println("verbonden"); }
  void onDisconnect(BLEServer *s) override {
    connected = false; mode = 0;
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

void sendEvt(uint8_t e) {
  if (!connected) return;
  evtChar->setValue(&e, 1);
  evtChar->notify();
}

void setup() {
  Serial.begin(115200);
  if (KID_PIN >= 0) pinMode(KID_PIN, INPUT_PULLUP);
  pinMode(BOOT_BTN, INPUT_PULLUP);
  if (LED_PIN >= 0) { pinMode(LED_PIN, OUTPUT); digitalWrite(LED_PIN, HIGH); }

  // ES7210 instellen via I2C
  Wire.begin(I2C_PIN_SDA, I2C_PIN_SCL);
  es7210_i2c_config_t i2c_conf = {};
  i2c_conf.i2c_addr = ES7210_ADDR;
  if (es7210_new_codec(&i2c_conf, &es7210) != ESP_OK) Serial.println("ES7210 niet gevonden");
  es7210_codec_config_t codec = {};
  codec.i2s_format = ES7210_I2S_FMT_I2S;
  codec.mclk_ratio = 256;
  codec.sample_rate_hz = RATE;
  codec.bit_width = ES7210_I2S_BITS_16B;
  codec.mic_bias = ES7210_MIC_BIAS_2V87;
  codec.mic_gain = ES7210_MIC_GAIN_30DB;     // 0..37,5 dB; dit is de belangrijkste volumeknop
  codec.flags.tdm_enable = false;
  if (es7210_config_codec(es7210, &codec) != ESP_OK) Serial.println("ES7210 config mislukt");
  es7210_config_volume(es7210, 40);

  i2s.setPins(I2S_PIN_BCK, I2S_PIN_WS, I2S_PIN_DOUT, I2S_PIN_DIN, I2S_PIN_MCK);
  i2s.setTimeout(1000);
  if (!i2s.begin(I2S_MODE_STD, RATE, I2S_DATA_BIT_WIDTH_16BIT, I2S_SLOT_MODE_STEREO)) {
    Serial.println("I2S starten mislukt");
  }

  BLEDevice::init("Fietskar");
  BLEDevice::setMTU(247);
  BLEServer *server = BLEDevice::createServer();
  server->setCallbacks(new ServerCB());
  BLEService *svc = server->createService(SVC_UUID);

  hbChar = svc->createCharacteristic(HB_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  hbChar->addDescriptor(new BLE2902());
  evtChar = svc->createCharacteristic(EVT_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  evtChar->addDescriptor(new BLE2902());
  audChar = svc->createCharacteristic(AUD_UUID, BLECharacteristic::PROPERTY_NOTIFY);
  audChar->addDescriptor(new BLE2902());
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
  static bool blink = false, prevPressed = false;

  bool haveAudio = readMic();          // blokkeert ~20 ms en bepaalt het tempo van de loop
  uint32_t now = millis();

  // kinderknop
  bool pressed = digitalRead(BOOT_BTN) == LOW || (KID_PIN >= 0 && digitalRead(KID_PIN) == LOW);
  if (pressed && !prevPressed && now - lastBtn > BTN_COOLDOWN) {
    lastBtn = now;
    if (connected && kidEnabled) {
      kidTalkUntil = now + KID_TALK_MS;
      sendEvt(1);
      Serial.println("kinderknop -> mic open");
    } else {
      Serial.println("kinderknop genegeerd");
    }
  }
  prevPressed = pressed;

  bool kidActive = kidTalkUntil && now < kidTalkUntil;
  if (kidTalkUntil && !kidActive) { kidTalkUntil = 0; sendEvt(2); }

  // geluid versturen
  bool streaming = connected && (mode == 1 || kidActive);
  if (streaming && haveAudio) {
    buildPacket();
    audChar->setValue(pkt, PKT_LEN);
    audChar->notify();
  }

  // diagnose
  while (Serial.available()) {
    char c = Serial.read();
    if (c == 't') { testTone = !testTone; Serial.printf("testtoon %s\n", testTone ? "AAN" : "uit"); }
  }
  static uint32_t lastDiag = 0;
  if (now - lastDiag >= 1000) {
    lastDiag = now;
    Serial.printf("mic ruw piek %5ld | na filter piek %5ld | %s%s\n", (long)rawPeak, (long)outPeak,
                  streaming ? "VERSTUURT" : "stil", testTone ? " (testtoon)" : "");
    rawPeak = 0; outPeak = 0;
  }

  // hartslag
  if (connected && now - lastHb >= 1000) {
    lastHb = now;
    hb++;
    hbChar->setValue((uint8_t *)&hb, 4);
    hbChar->notify();
  }

  // led (actief laag), alleen als er een led-pin is
  if (LED_PIN < 0) {
    // niets
  } else if (!connected) {
    if (now - lastBlink > 500) { lastBlink = now; blink = !blink; digitalWrite(LED_PIN, blink ? LOW : HIGH); }
  } else {
    digitalWrite(LED_PIN, streaming ? LOW : HIGH);
  }
}
