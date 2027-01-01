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
    const std::string other = "u:object_r:activity_service:s0";
    const auto query = client + " " + other + " 1 2";
    const auto table = other + "\nu:object_r:default_android_service:s0\n";
    for (const auto& invalid : {other, other + "\n" + other + "\n", other + " \n",
                                std::string(service) + "\n", std::string(reader) + "\n",
                                std::string("u:object_r::s0\n"), other + std::string(1, '\0') + "\n",
                                std::string("u:object_r:x:s0 1 2\n")}) {
        assert(negative_finds(invalid).empty());
    }
    Registry trial{negative_finds(table)};
    assert(trial.negatives.size() == 2);
    auto note = [&](const std::string& q) { return trial.note(decide(own, q), q); };
    for (const auto& step : {add, list, find}) {
        assert(note(query) == 0);
        assert(note(step) == 0);
    }
    assert(decide(own, query) == Action::deny);
    assert(note(query) == 1);
    assert(note(client + " u:object_r:default_android_service:s0 1 2") == 2);
    assert(note(find) == 0 && decide(own, find) == Action::find);
    for (const auto& invalid : {client + " " + other + " 1 1", own + " " + other + " 1 2",
                                client + " " + other + " 1 4", client + " " + other + " 1 3",
                                client + " " + other + " 2 2", client + " u:object_r:absent:s0 1 2",
                                query + " ", query + std::string(1, '\0')}) {
        assert(decide(own, invalid) == Action::deny && note(invalid) == 0);
    }
    assert(!std::strcmp(rejection(own, query), "READER_FIND"));
    assert(!std::strcmp(rejection(own, own + " " + other + " 1 1"), "MANAGER_ADD"));
    assert(!std::strcmp(rejection(own, "private"), "SOURCE"));
    assert(!std::strcmp(rejection(own, query + " "), "FORMAT"));
    puts("Only mapped reader finds after all three registry checks qualify for a nonterminal denial.");
    puts("Narrow registry policy accepted add/list/find and rejected mismatched labels, classes and masks.");
}
