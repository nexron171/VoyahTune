package main

import (
	"context"
	"sync"
	"time"

	"voyahtune/unified-loader/lifecycle"
)

type agentWorkers struct {
	manager   *nativeSupervisor
	context   context.Context
	group     *sync.WaitGroup
	processes *processCatalog
	targets   map[string]bool
}

func (workers *agentWorkers) watchDynamic() {
	for workers.context.Err() == nil {
		if workers.manager.engine.Snapshot().Phase == lifecycle.Running && workers.manager.admissionBlock() == nil {
			workers.refreshDynamic()
		}
		if !wait(workers.context, 5*time.Second) {
			return
		}
	}
}

func (workers *agentWorkers) refreshDynamic() {
	workers.prepareCatalog()
	manager := workers.manager
	dynamic := nativeDynamicAgents(
		manager.readSetting(workers.context, "voyahtune_fullscreen_apps"),
	)
	audio := navigationAudioAgents(manager.readSetting(workers.context, "voyahtune_navigation_audio_apps"))
	gpsSetting := manager.readSetting(workers.context, "voyahtune_disable_gps_time")
	processes, err := workers.processes.snapshot()
	if err != nil {
		return
	}
	dynamic = append(dynamic, navigationAudioFromProcesses(processes, audio)...)
	wanted := make(map[string]bool, len(dynamic))
	for _, agent := range dynamic {
		wanted[agent.ID] = true
	}
	manager.mutex.Lock()
	for id, agent := range manager.agents {
		if agent.Condition == "disable-gps-time" {
			// An unavailable settings provider must not briefly re-enable GPS.
			if gpsSetting != "" {
				manager.wanted[id] = gpsSetting == "1"
			}
		} else if agent.Dynamic {
			manager.wanted[id] = wanted[id]
		}
	}
	var added []nativeAgentConfig
	for _, agent := range dynamic {
		if _, known := manager.agents[agent.ID]; !known && len(manager.agents)+len(added) < 128 {
			added = append(added, agent)
		}
	}
	manager.mutex.Unlock()
	workers.start(added)
}

func (workers *agentWorkers) prepareCatalog() {
	if workers.processes == nil {
		workers.processes = &processCatalog{procRoot: workers.manager.procRoot}
	}
}

func (workers *agentWorkers) start(agents []nativeAgentConfig) {
	if workers.context.Err() != nil {
		return
	}
	workers.prepareCatalog()
	manager := workers.manager
	manager.mutex.Lock()
	for _, agent := range agents {
		manager.agents[agent.ID] = agent
		manager.wanted[agent.ID] = agent.Condition != "disable-gps-time"
	}
	manager.mutex.Unlock()
	for _, agent := range agents {
		manager.report(agent, processIdentity{}, "waiting", "", nil, nil, "")
	}
	for _, agent := range agents {
		if workers.targets[agent.Target] {
			continue
		}
		workers.targets[agent.Target] = true
		workers.group.Add(1)
		go func() {
			defer workers.group.Done()
			for workers.context.Err() == nil {
				identity, err := workers.processes.find(agent.Target)
				manager.cycleProcess(workers.context, agent.Target, identity, err)
				if !wait(workers.context, time.Second) {
					return
				}
			}
		}()
	}
}
