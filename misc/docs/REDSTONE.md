# Redstone compiler (roadmap Phase E): design note

Decided 5 Dec 2026: redstone is **computed, not generated**. The voxel generator never makes circuits. Logic is exact and
one wrong block breaks it, the generator works in 4×4×4 chunks and lumps every redstone part into one class, and there
is almost no labelled redstone data. A deterministic compiler fits better: every step can be checked and it needs no
training data.

```
words ──► 9B talk model ──► logic spec (short JSON)
                                │
                                ▼
                   LogicCompiler: expressions ──► NOR netlist (shared subexpressions, no double NOT)
                                │
                                ▼
                   placement: levers south, gates in rows by logic depth, outputs north
                                │
                                ▼
                   WiringRouter: A* per net, clearance rules, repeaters every ≤ 14 dust
                                │
                                ▼
                   plan JSON + truth-table tests ──► PlanParser / PlanValidator ──► BuildJob ──► RedstoneTester
```

## 1. Logic spec (what the model writes)

```json
{"inputs":  [{"name":"a","type":"lever"}, {"name":"b","type":"lever"}],
 "outputs": [{"name":"light","type":"lamp","expr":"a and not b"}]}
```
- Expressions: names, `and`, `or`, `not`, `xor`, parentheses (also `&`, `|`, `!`, `^`).
- Prototype: lever inputs and lamp outputs only, at most 4 inputs (16 test steps).
- Later: `button` and `pressure_plate` inputs; `piston`, `door`, `dispenser` and `note_block` outputs; stateful parts
  `toggle(a)`, `pulse(a, ticks)` and `clock(ticks)` as **verified library modules** with declared ports (section 5).
- `/aibuild redstone <name> = <expr>; ...` takes the same thing as text, for testing without a model.

## 2. One gate type: the torch NOR

Every gate is a solid block `B` with up to three input wires pointing into it (south, east, west) and a
`redstone_wall_torch` on its north face. The torch is off when any input is on, so the gate is NOR. Two wires that
point into the same block don't connect to each other, so gate inputs are isolated without repeaters.
- NOT a = NOR(a); OR(a, b) = NOR(NOR(a, b)); AND(a, b) = NOR(NOT a, NOT b); XOR = AND(OR(a, b), NOT AND(a, b)).
- Inputs of more than three terms are split into a tree.
- `NOT NOT x` is removed and equal subexpressions share one gate (a gate output can feed several gates).
- Facts used, already checked against the 26.1.2 source for `SystemPrompt`: a wall torch's `facing` points away from
  its wall; a torch powers adjacent wire; a wire line powers the block at its end; a block powered by wire powers the
  torch on it but not adjacent wire; a lever powers adjacent wire; a lamp is `lit=true` when powered.

## 3. Placement

Everything stands on one stone floor (y = 0). Parts and wire are on y = 1, and the signal runs from south to north.
- Levers sit in a row on the south edge, inputs in order.
- Gates go in rows by logic depth (depth 1 nearest the levers), spread in x.
- Lamps sit in a row on the north edge, outputs in order.
- Rows are 6 blocks apart and columns 6 apart, so wires have room. Each row is ordered by the mean x of its sources.
  If routing fails, the order is shuffled (8 tries per spacing) and the spacing grows (6×6, 7×8, 8×9, 9×11).

## 4. WiringRouter

- **Order:** one net per gate or lever output, routed shortest first. Each sink is reached from the nearest cell of
  the net routed so far, so a net becomes a tree (fan-out).
- **A\*:** 4-connected, cost 1 per step plus a small cost per turn.
- **Clearance:** a wire cell may not touch, side to side, a wire of another net or any part of another net (block,
  torch, lever, lamp). That keeps wires from merging and stops torches and levers from powering foreign wires.
- **Ports:**
  - Input port: the wire cell in front of a gate input, lamp or other sink. Its only wire neighbour is the cell it is
    approached from, so it points straight into the block.
  - Output port: the cell after a torch or lever.
- **Signal strength:** wire loses 1 per block from 15. Walking each new branch from its source, a repeater (facing =
  the side the signal comes from) replaces the wire on a straight cell before strength would drop below 2.
- **Output:** a `fill` for the floor, then `blocks` ops grouped by block state. Tests use the existing format.

## 5. Library modules (next step)

Stateful parts (T flip-flop, pulse extender, clock, 2×2 piston door) are taught once with
`/aibuild library learn` and verified in the world. They then need **ports** in their `.meta.json`: positions and
sides where a wire may enter or leave, plus the behaviour (`toggle`, `pulse`, `clock`, `actuator`). The compiler
treats a module as a big cell with those ports, and the router connects it like a gate.
- Fitting a circuit into a building: place the module first, then let the voxel generator fill in the building
  around it (MaskGIT inpainting, keeping the module's area fixed).

## 6. Tests

- Levers start off. One `none` test checks the outputs with every input off. Then each test flips one lever, in
  Gray-code order so every combination is visited once, and checks every lamp's `lit` against the truth table.
- `wait_ticks` is 4 + 2 × (gate depth) + 2 per repeater on the longest path, at least 10 and at most 60.
- `RedstoneTester` runs them as for any plan. Function is only proven in the world; offline checks cover parsing,
  support rules and clearance only.

## 7. Where the model fits

The 9B only writes the logic spec, a few dozen tokens. Layout and wiring take no model calls, and a failed test is
reported with the netlist and truth table so a person (or later the model) can see which gate is wrong.

## Status (5 Dec 2026)

- Prototype in `builder/redstone/` (`LogicSpec`, `LogicCompiler`, `WiringRouter`) and `/aibuild redstone`:
  combinational logic, levers to lamps. The compiler checks its netlist against the expressions before laying it out.
- Offline check (scratch harness, not in the repo): 14 expressions compiled, parsed by `PlanParser` and checked by
  `PlanValidator`, then run in a small block-level simulator that reads only the placed blocks (dust shapes, torches,
  repeaters, lamps). 11 passed every truth-table row with no validator errors: NOT, buffer, AND, OR,
  `a and not b`, XOR, XNOR, 2:1 multiplexer, 4-input AND and OR, and a two-output circuit. Compile time 0 to 63 ms.
- The other 3 (majority of three, half adder, full adder) need two wires to cross, so the compiler refuses them with a
  message. **Next:** a wire crossing. One layer is not enough: dust on glass carries a signal up but not down, and a
  bridge over a wire lets the two nets connect diagonally. Options: a short repeater bridge on y = 2 with solid blocks
  only where nothing else touches, or a second routing layer.
- Not proven in the world yet: the simulator is not Minecraft. The first in-world run is the real test
  (`RedstoneTester` runs the truth table automatically after building).
- Not yet: talk integration (spec from the model), library-module ports, buttons and stateful parts, inpainting.
