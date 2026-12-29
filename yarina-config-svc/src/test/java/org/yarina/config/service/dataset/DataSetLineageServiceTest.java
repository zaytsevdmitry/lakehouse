/*
 * "Yarina dataset self service" - the services set for managing data changes based on a metadata-driven approach
 * Copyright (C) 2026  Dmitry Zaytsev https://github.com/zaytsevdmitry/yarina
 * 
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * 
 *     https://www.apache.org/licenses/LICENSE-2.0.txt
 * 
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.yarina.config.service.dataset;

import org.junit.jupiter.api.Test;
import org.yarina.client.api.dto.configs.DagEdgeDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetLineageDTO;
import org.yarina.config.entities.dataset.DataSet;
import org.yarina.config.entities.dataset.DataSetSource;
import org.yarina.config.repository.dataset.DataSetSourceRepository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DataSetLineageServiceTest {

    private final DataSetSourceRepository dataSetSourceRepository = mock(DataSetSourceRepository.class);
    private final DataSetLineageService dataSetLineageService =
            new DataSetLineageService(dataSetSourceRepository);
    private final Map<String, List<DataSetSource>> bySource = new HashMap<>();
    private final Map<String, List<DataSetSource>> byDataSet = new HashMap<>();

    private DataSet dataSet(String keyName) {
        DataSet dataSet = new DataSet();
        dataSet.setKeyName(keyName);
        return dataSet;
    }

    private DataSetSource dataSetSource(String sourceKeyName, String dataSetKeyName) {
        DataSetSource dataSetSource = new DataSetSource();
        if (sourceKeyName != null) {
            dataSetSource.setSource(dataSet(sourceKeyName));
        }
        if (dataSetKeyName != null) {
            dataSetSource.setDataSet(dataSet(dataSetKeyName));
        }
        return dataSetSource;
    }

    /** Registers a directed edge {@code source -> consumer} in both repository lookup directions. */
    private void givenEdge(String source, String consumer) {
        DataSetSource row = dataSetSource(source, consumer);
        List<DataSetSource> consumers = bySource.computeIfAbsent(source, ignored -> new ArrayList<>());
        List<DataSetSource> sources = byDataSet.computeIfAbsent(consumer, ignored -> new ArrayList<>());
        consumers.add(row);
        sources.add(row);
        when(dataSetSourceRepository.findBySourceKeyName(source)).thenReturn(consumers);
        when(dataSetSourceRepository.findByDataSetKeyName(consumer)).thenReturn(sources);
    }

    private DagEdgeDTO dagEdge(String from, String to) {
        DagEdgeDTO edge = new DagEdgeDTO();
        edge.setFrom(from);
        edge.setTo(to);
        return edge;
    }

    @Test
    void findLineageBuildsUpstreamAndDownstreamCone() {
        DataSetSource upstream = dataSetSource("source_a", "target_ds");
        DataSetSource downstream = dataSetSource("target_ds", "consumer_b");

        when(dataSetSourceRepository.findBySourceKeyName("target_ds")).thenReturn(List.of(downstream));
        when(dataSetSourceRepository.findByDataSetKeyName("target_ds")).thenReturn(List.of(upstream));

        DataSetLineageDTO lineage = dataSetLineageService.findLineage("target_ds", null, null);

        assertThat(lineage.getVertices()).containsExactly("target_ds", "source_a", "consumer_b");
        assertThat(lineage.getEdges()).containsExactlyInAnyOrder(
                dagEdge("source_a", "target_ds"),
                dagEdge("target_ds", "consumer_b"));

        verify(dataSetSourceRepository).findBySourceKeyName("target_ds");
        verify(dataSetSourceRepository).findByDataSetKeyName("target_ds");
        // Each direction is traversed only once: no reverse lookup from discovered neighbours.
        verify(dataSetSourceRepository, never()).findBySourceKeyName("source_a");
        verify(dataSetSourceRepository, never()).findByDataSetKeyName("consumer_b");
    }

    @Test
    void findLineageDoesNotLeakIntoParallelBranches() {
        givenEdge("A", "B");
        givenEdge("A", "C");
        givenEdge("C", "D");
        givenEdge("B", "E");

        DataSetLineageDTO lineage = dataSetLineageService.findLineage("B", null, null);

        assertThat(lineage.getVertices()).containsExactly("B", "A", "E");
        assertThat(lineage.getEdges()).containsExactlyInAnyOrder(
                dagEdge("A", "B"),
                dagEdge("B", "E"));
        verify(dataSetSourceRepository, never()).findBySourceKeyName("A");
        verify(dataSetSourceRepository, never()).findBySourceKeyName("C");
        verify(dataSetSourceRepository, never()).findByDataSetKeyName("E");
    }

    @Test
    void findLineageTraversesEachDirectionBreadthFirst() {
        givenEdge("source_a", "target_ds");
        givenEdge("grand_source", "source_a");
        givenEdge("target_ds", "consumer_b");
        givenEdge("consumer_b", "leaf_c");

        DataSetLineageDTO lineage = dataSetLineageService.findLineage("target_ds", null, null);

        assertThat(lineage.getVertices()).containsExactly(
                "target_ds", "source_a", "grand_source", "consumer_b", "leaf_c");
        assertThat(lineage.getEdges()).containsExactlyInAnyOrder(
                dagEdge("source_a", "target_ds"),
                dagEdge("grand_source", "source_a"),
                dagEdge("target_ds", "consumer_b"),
                dagEdge("consumer_b", "leaf_c"));
    }

    @Test
    void findLineageHonorsUpstreamAndDownstreamDepth() {
        givenEdge("level2_source", "level1_source");
        givenEdge("level1_source", "target_ds");
        givenEdge("target_ds", "level1_consumer");
        givenEdge("level1_consumer", "level2_consumer");

        DataSetLineageDTO depth1 = dataSetLineageService.findLineage("target_ds", 1, 1);
        assertThat(depth1.getVertices()).containsExactly(
                "target_ds", "level1_source", "level1_consumer");
        assertThat(depth1.getEdges()).containsExactlyInAnyOrder(
                dagEdge("level1_source", "target_ds"),
                dagEdge("target_ds", "level1_consumer"));
        verify(dataSetSourceRepository, never()).findByDataSetKeyName("level1_source");
        verify(dataSetSourceRepository, never()).findBySourceKeyName("level1_consumer");

        DataSetLineageDTO depth2 = dataSetLineageService.findLineage("target_ds", 2, 2);
        assertThat(depth2.getVertices()).containsExactly(
                "target_ds", "level1_source", "level2_source", "level1_consumer", "level2_consumer");
        assertThat(depth2.getEdges()).containsExactlyInAnyOrder(
                dagEdge("level1_source", "target_ds"),
                dagEdge("level2_source", "level1_source"),
                dagEdge("target_ds", "level1_consumer"),
                dagEdge("level1_consumer", "level2_consumer"));
    }

    @Test
    void findLineageHonorsZeroDepth() {
        givenEdge("source_a", "target_ds");
        givenEdge("target_ds", "consumer_b");

        DataSetLineageDTO noUpstream = dataSetLineageService.findLineage("target_ds", 0, null);
        assertThat(noUpstream.getVertices()).containsExactly("target_ds", "consumer_b");
        assertThat(noUpstream.getEdges()).containsExactly(dagEdge("target_ds", "consumer_b"));
        verify(dataSetSourceRepository, never()).findByDataSetKeyName("target_ds");

        clearInvocations(dataSetSourceRepository);
        DataSetLineageDTO noDownstream = dataSetLineageService.findLineage("target_ds", null, 0);
        assertThat(noDownstream.getVertices()).containsExactly("target_ds", "source_a");
        assertThat(noDownstream.getEdges()).containsExactly(dagEdge("source_a", "target_ds"));
        verify(dataSetSourceRepository, never()).findBySourceKeyName("target_ds");

        clearInvocations(dataSetSourceRepository);
        DataSetLineageDTO targetOnly = dataSetLineageService.findLineage("target_ds", 0, 0);
        assertThat(targetOnly.getVertices()).containsExactly("target_ds");
        assertThat(targetOnly.getEdges()).isEmpty();
        verifyNoInteractions(dataSetSourceRepository);
    }

    @Test
    void findLineageTerminatesOnCycles() {
        givenEdge("target_ds", "cycle_b");
        givenEdge("cycle_b", "target_ds");
        givenEdge("target_ds", "target_ds");

        DataSetLineageDTO lineage = dataSetLineageService.findLineage("target_ds", null, null);

        assertThat(lineage.getVertices()).containsExactly("target_ds", "cycle_b");
        assertThat(lineage.getEdges()).containsExactlyInAnyOrder(
                dagEdge("cycle_b", "target_ds"),
                dagEdge("target_ds", "cycle_b"),
                dagEdge("target_ds", "target_ds"));
    }

    @Test
    void findLineageSkipsRowsWithoutDataSetOrSource() {
        DataSetSource qualityOnly = dataSetSource("source_a", null);
        DataSetSource brokenEdge = dataSetSource(null, "source_a");
        when(dataSetSourceRepository.findBySourceKeyName("source_a")).thenReturn(List.of(qualityOnly));
        when(dataSetSourceRepository.findByDataSetKeyName("source_a")).thenReturn(List.of(brokenEdge));

        DataSetLineageDTO lineage = dataSetLineageService.findLineage("source_a", null, null);

        assertThat(lineage.getVertices()).containsExactly("source_a");
        assertThat(lineage.getEdges()).isEmpty();
    }

    @Test
    void findLineageReturnsOnlySelfVertexWhenNoRelations() {
        when(dataSetSourceRepository.findBySourceKeyName("lonely_ds")).thenReturn(List.of());
        when(dataSetSourceRepository.findByDataSetKeyName("lonely_ds")).thenReturn(List.of());

        DataSetLineageDTO lineage = dataSetLineageService.findLineage("lonely_ds", null, null);

        assertThat(lineage.getVertices()).containsExactly("lonely_ds");
        assertThat(lineage.getEdges()).isEmpty();
    }

    @Test
    void findLineageReturnsEmptyResultForNullKey() {
        DataSetLineageDTO lineage = dataSetLineageService.findLineage(null, null, null);

        assertThat(lineage.getVertices()).isEmpty();
        assertThat(lineage.getEdges()).isEmpty();
    }
}
