---
title: "Undo, Skip, Explain: Compensation and Observability for LangChain4j Agents"
description: "A follow-up to my Devoxx series on LangChain4j agentic patterns: rolling back what agents already did when a workflow fails, handling agents that are unavailable, and the new listener hooks that tell you what was skipped and what the planner paid for."
tags: [java, langchain4j, ai]
author: Loïc
draft: true
---
<!-- TODO(Loïc): add a cover image (image: compensation-cover.jpg) and remove draft: true -->

In [the last article of the series](/posts/agents-in-production-observability-model-routing-and-resilience-with-langchain4j/), we made failures survivable: bounded retries, fallback values, optional agents. But there's a question I didn't answer. What happens to the things an agent already did before the workflow failed?

<!-- TODO(Loïc): a personal opener would fit here, e.g. a project where a half-finished process left data in a weird state. -->

Picture the Barkville rescue workflow. Dig books the digger, Zoom reserves the rescue van, and then Doc fails because the radio is down. The workflow throws an exception. Great. But the digger is still booked and the van is still reserved, and nobody will use them. In a real system, that's money taken from an account, an email sent, a stock reserved.

This article covers how LangChain4j can undo those actions, how it deals with agents that are just not there, and the listener hooks added since my talk that tell you what your system skipped and what it cost.

The code targets `langchain4j-agentic` 1.25.1-beta35. That patch release matters for compensation, I'll explain why below.

## Compensation: The Saga Pattern for Agents

If you've worked with microservices, you know the saga pattern. Each step that changes something has a compensating step that undoes it. When a later step fails, you run the compensations backwards. LangChain4j does the same for tools.

It starts in core LangChain4j, not in the agentic module. Next to a tool, you write the method that undoes it, and you link them with `@CompensateFor`:

```java
public class Bookings {

    @Tool("Books the digger for a rescue")
    String bookDigger(@P(name = "place") String place) {
        String id = diggerService.book(place);
        return "booked " + id;
    }

    @CompensateFor("bookDigger")
    void cancelDigger(ToolExecution execution) {
        diggerService.cancel(idFrom(execution.result()));
    }
}
```

The compensating method either takes the same parameters as the tool, or a single `ToolExecution`, which gives you the original request and the result. I prefer the second one: most of the time, you need what the tool returned (an id, a reference) to undo it. The link is checked when the agent is built, so a typo in the tool name fails fast.

Then, in the agentic module, you switch compensation on for a workflow:

```java
RescueMission mission = AgenticServices.sequenceBuilder(RescueMission.class)
        .subAgents(dig, zoom, doc)
        .compensateOnError(true)
        .outputKey(RescueStatus.class)
        .build();
```

Or with the declarative API, `@SequenceAgent(compensateOnError = true, ...)`. The flag exists on every workflow annotation and builder, and on the supervisor too.

Now, when Doc fails, LangChain4j runs `cancelVan`, then `cancelDigger`: every compensable tool call made during this run, across all agents, newest first. The exception still reaches you. Compensation cleans up, it doesn't pretend the failure didn't happen.

### The traps

This one surprised me, so please read it twice: compensation runs before your error handler. If your handler returns `retry()` or a fallback `result(...)`, the workflow continues, but the bookings are already cancelled. And `retry()` only runs the failing agent again, not the ones before it. So if you combine compensation with a recovering error handler, you'll get a successful workflow with nothing booked.

It goes further. When a tool fails inside an agent, the default behavior is to send the error to the model so it can try something else. The agent doesn't fail. But compensation is triggered by the tool error itself. So everything compensable that ran before is undone, and the workflow can still end successfully.

A few more:

- Only tool calls with a compensating action are covered. Whatever a non-AI agent did, LangChain4j can't undo it for you.
- If a compensation fails, it's logged as a warning and the others still run. There's no retry. Make your compensations simple and idempotent.
- Once a run succeeded, there's nothing left to roll back. Compensation only covers the run in progress.
- With parallel or async agents, "newest first" means in the order the tool calls finished, not the order you declared the agents.

### Why 1.25.1 matters

Before 1.25.1, compensation was a bit too eager. If an agent was shared between a workflow with `compensateOnError` and one without, its tool calls were compensated in both. Since 1.25.1, the decision is made per invocation: an agent is compensated only when it runs under a workflow that asked for it. If you rely on compensation, please use 1.25.1 or later.

## When an Agent Isn't There: AgentUnavailableException

Since the talk, some agents are resolved lazily. An agent that runs on another system (we'll look at those in the next article) only fetches its description the first time it's needed. If the other system is down, you get an `AgentUnavailableException`, which tells you the name of the agent with `agentName()`.

The supervisor handles it for you: it leaves the unavailable agent out of the current run, logs a warning, and tries it again on the next one. With a workflow, it's up to you. The exception reaches your error handler wrapped in an `AgentInvocationException`, so walk the cause chain:

```java
.errorHandler(ctx -> {
    for (Throwable t = ctx.exception(); t != null; t = t.getCause()) {
        if (t instanceof AgentUnavailableException unavailable) {
            return ErrorRecoveryResult.result("(" + unavailable.agentName() + " is not answering)");
        }
    }
    return ErrorRecoveryResult.throwException();
})
```

A failed resolution isn't cached, so the next call tries again. And `retry()` happens immediately, without any delay. If the other system is down, retrying right away won't help much. Same advice as in the last article: keep a counter.

## See What Didn't Happen: onAgentSkipped

In the last article, I said that when an optional agent is skipped, whatever reads its output has to expect `null`. Back then, that skip was just a log line. Since 1.24, `AgentListener` has a hook for it:

```java
public class SkipListener implements AgentListener {

    @Override
    public boolean inheritedBySubagents() {
        return true;
    }

    @Override
    public void onAgentSkipped(AgentSkipped skipped) {
        log.info("{} skipped: {}", skipped.agentName(), skipped.reason());
    }
}
```

There are two reasons you'll see: an activation condition that was false, with its description, or a missing argument on an optional agent, with the name of the argument. That's why I always give my activation conditions a description now: `activationCondition("someone is hurt", scope -> ...)`. With the one-argument version, the reason says `<unknown>`. Good luck debugging that at 3 a.m.

The reason is a plain string, not an enum, so don't build logic on its exact text. And the branches a conditional workflow didn't pick are not reported as skipped. Only an agent's own activation condition triggers the hook.

## What Did the Planner Cost? onPlannerModelResponse

With the patterns from the series, the planner itself can call a model: the supervisor decides what to do next, the decision router asks who should answer. Those calls cost tokens too, and before 1.24 you couldn't see them separately.

`onPlannerModelResponse` gives you the planner's model calls, with the token usage and the model name:

```java
@Override
public void onPlannerModelResponse(PlannerModelResponse response) {
    if (response.tokenUsage() != null) {
        metrics.recordPlannerTokens(response.agentName(), response.tokenUsage().totalTokenCount());
    }
}
```

The built-in planners report their calls. If you wrote your own planner, like we did in [the BDI article](/posts/beliefs-desires-intentions-bdi-agents-and-custom-planners-with-langchain4j/), and it calls a model, you have to report it yourself through the planning context. Otherwise those tokens stay invisible.

## Reuse Your Existing Listeners

If you already use LangChain4j outside the agentic module, you might have `AiServiceListener`s: one that records token usage, one that logs tool calls. You don't have to rewrite them as agent listeners. There's a bridge:

```java
RescueMission mission = AgenticServices.sequenceBuilder(RescueMission.class)
        .subAgents(dig, zoom, doc)
        .listener(AgentListener.forAiServiceListeners(true, tokenUsageListener, toolLogger))
        .build();
```

The `true` means the bridge is inherited by sub-agents, and you want that: workflows don't call models themselves, only the AI agents inside them do. The catch: your existing listeners receive the raw events without knowing which agent produced them. If you need to attribute tokens to an agent, implement `onAgentAiServiceEvent` on an agent listener instead. It gives you the same events with the agent attached.

## The HTML Report Got Better

The `AgentMonitor` report I showed in the last article picked up all of this. Since 1.24, it shows:

- the model used by each agent, in a new column,
- the planner's own token usage, separate from the sub-agents,
- skipped agents, greyed out, with the reason,
- unavailable agents, with the error as their description,
- runs suspended on a human-in-the-loop step.

<!-- TODO(Loïc): a screenshot of a report with a skipped agent would be useful here. -->

It's still not a replacement for real tracing in production. But when someone tells me "Doc never answers", a greyed-out row saying "activation condition is false: someone is hurt" ends the investigation pretty fast.

## Wrap Up

Three things to remember, only three:

1. Compensation is the saga pattern for tools: `@CompensateFor` next to the tool, `compensateOnError(true)` on the workflow, and use 1.25.1 or later.
2. Compensation runs before your error handler. Don't combine it with a retry without thinking about what's already been undone.
3. Give your activation conditions a description and plug in `onAgentSkipped`. The question you'll ask the most is "why didn't this agent run?", and now you can answer it.

The [agentic tutorial in the LangChain4j documentation](https://docs.langchain4j.dev/tutorials/agents/) has a section on compensation. Be careful, the docs follow the main branch and sometimes describe features that aren't released yet, like rollbacks you can refuse. Check them against the version you use.

In the next article, we'll look at agents that don't live in your JVM: A2A agents, MCP tools wrapped as agents, and the agent registry.
