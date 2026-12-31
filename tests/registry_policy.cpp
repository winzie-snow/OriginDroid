// SPDX-License-Identifier: GPL-3.0-only
#include "trial_policy.h"
#include <cassert>

int main(int argc, char** argv) {
    using namespace origin_policy;
    if (argc == 2 && !std::strcmp(argv[1], "serve")) return run();
    const std::string own = "u:r:fixture:s0";
    const std::string client = reader;
    const std::string add = own + " " + service + " 1 1";
    const std::string find = client + " " + service + " 1 2";
    const std::string list = client + " " + own + " 1 4";
    assert(decide(own, add) == Action::add);
    assert(decide(own, find) == Action::find);
    assert(decide(own, list) == Action::list);
    for (const auto& bad : {add + " ", list + " trailing", find + std::string(1, '\0'),
                            client + " " + service + " 1 1", own + " " + service + " 1 7",
                            own + " " + service + " 2 1", client + " " + service + " 1 4",
                            client + " " + own + " 1 2", own + " " + own + " 1 4",
                            own + " u:object_r:default_android_service:s0 1 1"}) {
        assert(decide(own, bad) == Action::deny);
    }
    assert(decide(client, find) == Action::deny);
    assert(decide("", find) == Action::deny);
    puts("Narrow registry policy accepted add/list/find and rejected mismatched labels, classes and masks.");
}
