"""Exercise the firmware's actual goal JSON with real controller segments."""
import argparse
import json
import pathlib
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
source = (ROOT / "motor_bench" / "CommServices.h").read_text(encoding="utf-8")
functions = source[source.index("static const char* goalKindName"):source.index("static esp_err_t apiGoal")]
harness = r'''
#include "Safety.h"
#include <cstdio>
#include <cstring>
static bool output(int, int, int) { return true; }
static motorbench::Controller controller(output,true,80,40,250);
static int mutex;
static const int portMAX_DELAY=0;
static void xSemaphoreTake(int, int) {}
static void xSemaphoreGive(int) {}
static uint32_t millis() { return 100; }
static const uint32_t encoderBoot=123;
static struct { float coastScale() const { return 1.0f; } } yawReg;
''' + functions + r'''
int main() {
  controller.yawInterface([](){return true;});
  const char* commands[]={"W1 1 1 1 ARC 400 90 60 1", "W1 1 1 1 ARC 400 -90 60 2",
                          "W1 1 1 1 ARC 400 90 -60 3", "W1 1 1 1 MOVE -500 60 4",
                          "W1 1 1 1 ROT 90 5"};
  for(const char* command:commands) {
    char line[193]; strcpy(line,command);
    if(!controller.executeWifi(line,100,2).ok) return 1;
    char out[768]; goalStateJson(out,sizeof out); puts(out);
    controller.externalStop();
  }
}
'''

parser = argparse.ArgumentParser()
parser.add_argument("--compiler", default="g++")
args = parser.parse_args()
with tempfile.TemporaryDirectory() as tmp:
    tmp = pathlib.Path(tmp)
    src, exe = tmp / "goal_json.cpp", tmp / "goal_json.exe"
    src.write_text(harness, encoding="utf-8")
    subprocess.run([args.compiler, "-std=c++17", "-I", str(ROOT / "motor_bench"), str(src), "-o", str(exe)], check=True)
    rows = [json.loads(line) for line in subprocess.check_output([str(exe)], text=True).splitlines()]

assert [(r["targetMm"], r["deg"], r["radiusMm"]) for r in rows] == [
    (628, 90, 400), (628, -90, 400), (-628, 90, 400), (-500, 0, 0), (0, 90, 0),
]
print("goal JSON: left, right, reverse, MOVE and ROT passed")
