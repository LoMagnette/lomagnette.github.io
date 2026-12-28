---
title: "Agents Next Door: A2A, MCP and Registry Agents with LangChain4j"
description: "A follow-up to my Devoxx series on LangChain4j agentic patterns: using agents that live on other systems through A2A, wrapping an MCP tool as an agent, picking agents from a registry, and letting an agent search its own tools."
tags: [java, langchain4j, ai, A2A]
author: Loïc
draft: true
---
<!-- TODO(Loïc): add a cover image (image: remote-agents-cover.jpg) and remove draft: true -->

In every demo of my Devoxx deep dive, all the puppies lived in the same JVM. That's convenient on stage. In a real company, it's rarely the case. The team next door already built an agent that checks the weather, another one exposes its tools through MCP, and you don't want to copy their code into your project. You want to call them.

<!-- TODO(Loïc): a personal opener would fit here, e.g. a client with several teams building agents separately. -->

The agentic module can mix local agents with agents that live elsewhere, and treat them all the same way. Most of it already existed when I gave the talk, but I didn't have time to show it, and it improved a lot since. This article covers A2A agents, MCP tools as agents, the agent registry, and tool search.

The code targets `langchain4j-agentic` 1.25.1-beta35.

## A2A Agents: Calling an Agent on Another System

If A2A is new to you, I wrote [an introduction to A2A](/posts/from-lonely-agents-to-talking-teams-an-introduction-to-a2a/). Short version: it's a protocol that lets agents talk to each other over HTTP. Each agent publishes an agent card, its business card, with what it can do.

First, the dependency. The A2A support lives in a separate module:

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-agentic-a2a</artifactId>
    <version>1.25.1-beta35</version>
</dependency>
```

Forget it, and the first call to `a2aBuilder` fails with an exception asking you to add it. At least it tells you.

Let's say the Barkville weather station runs as an A2A agent on another server. From the puppies' point of view, it's just another agent:

```java
public interface WeatherStation {
    @Agent
    String forecast(@V("place") String place);
}

WeatherStation weather = AgenticServices.a2aBuilder("http://weather.barkville.local", WeatherStation.class)
        .name("weather")
        .description("Gives the weather forecast for a place in Barkville")
        .outputKey("forecast")
        .resolutionTimeout(Duration.ofSeconds(10))
        .build();

StormRound round = AgenticServices.sequenceBuilder(StormRound.class)
        .subAgents(weather, sniff, mergeReports)
        .outputKey(SafetyReport.class)
        .build();
```

No magic here. The parameters are sent as text parts of an A2A message, and the text of the answer is parsed into your return type. The rest of the workflow doesn't know the weather station is remote.

The declarative version uses `@A2AClientAgent`, with the URL either in the annotation or from an `@A2AServerUrlSupplier` method. Please use the supplier: hardcoding a URL in an annotation is a good way to call production from your laptop.

### What changed since the talk

When I gave the talk, the builder fetched the agent card immediately. If the other system was down, you couldn't even build your agentic system. Now the card is fetched lazily, on the first call, and you can set the `name` and `description` yourself.

Do it. Without a description, the agent needs the card to describe itself. If it's in a supervisor, the supervisor fetches the card on its first run to know what the agent does, so your whole supervisor depends on the remote agent being up. With a description, the card can wait.

When the card can't be fetched, or the fetch takes longer than the resolution timeout, you get an `AgentUnavailableException`, covered in [the previous article](/posts/undo-skip-explain-compensation-and-observability-for-langchain4j-agents/). The default timeout is 30 seconds, which is long when a user is waiting.

### Authentication: two different things

This one is easy to get wrong. `agentCardHeaders(...)` (or `@A2AAgentCardHeaders`) only applies to fetching the card:

```java
.agentCardHeaders(() -> Map.of("Authorization", "Bearer " + tokens.get()))
```

The messages themselves are configured separately, with `clientCustomizer(...)` on the underlying A2A client, or with an `A2AClientConfigurator` registered through the ServiceLoader if you need headers computed for every message. And be careful with the declarative `@A2AClientCustomizer`: it runs when the system is built, so a token computed there is the token of whoever built the system. For per-request credentials, use the configurator.

### When the remote agent needs a human

The nice surprise: if the remote task stops because it needs input from a user, the agentic system suspends, like with a [human-in-the-loop](/posts/langchain4j-agentic-workflows-from-ai-calls-to-multi-agent-systems-in-java/) step. When you provide the answer later, it's sent back to the remote agent as a continuation. A task that fails, is cancelled or rejected on the other side throws an exception, and your error handler takes over.

## MCP Tools as Agents

MCP is for tools, A2A is for agents. As I said in my A2A introduction: you call the plumber, not the wrench. But sometimes, the step you need in your workflow is exactly one tool. Writing an AI agent whose only job is to call that tool is a waste of tokens.

That's what `McpAgent` does. It wraps a single MCP tool as a non-AI agent. The inputs from the scope become the tool arguments, and the tool result becomes the output. No model involved.

```xml
<dependency>
    <groupId>dev.langchain4j</groupId>
    <artifactId>langchain4j-agentic-mcp</artifactId>
    <version>1.25.1-beta35</version>
</dependency>
```

```java
UntypedAgent mapLookup = McpAgent.builder(() -> DefaultMcpClient.builder().transport(transport).build())
        .toolName("find_on_map")
        .inputKeys("place")
        .outputKey("coordinates")
        .description("Finds the coordinates of a place in Barkville")
        .resolutionTimeout(Duration.ofSeconds(5))
        .build();
```

Note that the entry point is `McpAgent.builder`, in the MCP module, not `AgenticServices`. The declarative version is `@McpClientAgent(toolName = ...)` with an `@McpClientSupplier` method.

Since 1.24, you can pass a supplier, and the client is only created and the tools listed on the first call, like the A2A card.

Traps:

- Always set `toolName`. If you don't and the server exposes several tools, the first call fails, not the build.
- One client is shared by every call of the agent, so no per-user credentials. And the agent never closes the client, that's your job.
- An MCP tool that returns an error throws an exception. It's not sent to a model, because there is no model.

## The Agent Registry

The registry answers a different question: how do I use an agent that another part of the application built, without depending on its code?

`AgentsRegistry` is a ServiceLoader SPI. A module implements it, builds its agents and exposes them by name. Another module asks for them:

```java
AgentInstance styleEditor = AgentsRegistry.get().getAgent("styleEditor");

UntypedAgent story = AgenticServices.sequenceBuilder()
        .subAgents(creativeWriter, styleEditor)
        .outputKey("story")
        .build();
```

Or declaratively:

```java
public interface StyleEditorFromRegistry {
    @RegistryAgent("styleEditor")
    String edit(@V("story") String story);
}
```

One thing that surprised me: no planner picks from the registry automatically. The registry gives you agents, and you decide where they go. If you want a supervisor to choose among all registered agents, you pass them all as sub-agents.

A few things to know:

- With `@RegistryAgent`, only the name counts. The method signature is ignored, and the inputs and output key are those of the registered agent.
- An unknown name throws when the system is built. Better than at 3 a.m.
- Two registries exposing the same name make `AgentsRegistry.get()` fail.
- The agent arrives already built, so you can't add an activation condition to it.

## Tool Search: When an Agent Has Too Many Tools

The last one isn't about remote agents, but it often comes with them. Once you start connecting MCP servers, an agent can end up with dozens of tools. Every tool description is sent to the model on every call. That costs tokens, and the more tools there are, the more the model gets confused.

Core LangChain4j has tool search strategies for that: the model first sees a search tool, and discovers the tools it needs. Since 1.24, agents support it too:

```java
var zoom = AgenticServices.agentBuilder(ZoomPlansRoute.class)
        .chatModel(model)
        .toolProvider(allTheTools)
        .toolSearchStrategy(new SimpleToolSearchStrategy())
        .build();
```

There's also a `VectorToolSearchStrategy` and one based on a decision model. In the declarative API, it's a `@ToolSearchStrategySupplier` method.

The consequence: your tool descriptions are now what the search runs on. A tool described as "does stuff" will never be found.

## Wrap Up

Three things to remember, only three:

1. A2A agents and MCP tools fit in your workflows like local agents. Add the right module, and always set a name, a description and a resolution timeout.
2. Card headers and message authentication are configured separately. Don't compute per-request credentials at build time.
3. The registry gives you agents by name. It doesn't choose them for you.

None of this was in my Devoxx demos. <!-- TODO(Loïc): link a demo branch if you add one. --> The [agentic tutorial in the LangChain4j documentation](https://docs.langchain4j.dev/tutorials/agents/) has more examples, and if you want the A2A side from scratch, my [A2A introduction](/posts/from-lonely-agents-to-talking-teams-an-introduction-to-a2a/) builds both a server and a client with Quarkus.

In the next and last follow-up, we'll look at systems that run for a long time: saving the scope, resuming after a restart, sharing context between agents, and streaming.
