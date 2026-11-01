/**
 * Processor contracts: the physical mapper, operators, pipelines, tasks, and results that execute a
 * decomposed physical plan.
 *
 * <p>Native counterpart: {@code src/processor} and {@code src/include/processor} of Ladybug {@code
 * v0.22.1}. Pipeline boundaries stay distinct from generated-block boundaries and task boundaries;
 * code generation is an execution backend inside an already mapped pipeline, never a substitute for
 * mapping.
 */
package io.github.semyonsinchenko.ladybug4j.processor;
