// SPDX-License-Identifier: GPL-3.0-only
#include "vinefb_reader.h"
#include "wayland/vinefb_sink.h"
#include <cassert>
#include <vector>

int main(int argc, char** argv) {
    assert(argc == 2);
    using namespace vine::wl;
    using namespace vine::display;
    std::string error;
    const uint32_t w = 576, h = 1280;
    assert(create_vinefb(argv[1], w, h, &error));
    VineFbSink sink;
    VineFbReader reader;
    assert(sink.open(argv[1]));
    assert(reader.open(argv[1], &error));
    std::vector<uint8_t> pixels(w * h * 4), output(pixels.size());
    for (size_t i = 0; i < pixels.size(); ++i) pixels[i] = i % 251;
    FrameInfo info;
    assert(reader.sequence() == 0);
    sink.frame(pixels.data(), 1, 1, 4, kShmAbgr8888);
    assert(reader.sequence() == 0);
    sink.frame(pixels.data(), w, h, w * 4, kShmAbgr8888);
    assert(reader.copy_frame(output.data(), w * 4, h, &info));
    assert(info.width == w && info.height == h && info.frame_count == 1);
    assert(output == pixels);

    std::vector<InputEvent> events;
    assert(parse_input_line("touch 5 1 2 3 0.0 1.0 8 0.5 0.7", &events, &error));
    assert(events.size() == 2 && events[0].kind == InputEvent::TouchDown && events[0].id == 8);
    assert(events[0].x == 0.5 && events[0].y == 0.7 && events[1].kind == InputEvent::TouchFrame);
    assert(parse_input_line("touch 6 1 2 3 0.0 1.0 8 0.5 0.7", &events, &error));
    assert(events.size() == 4 && events[2].kind == InputEvent::TouchUp && events[2].id == 8);
    assert(!parse_input_line("touch 0 2 1 3 0.1 0.1", &events, &error));
}
