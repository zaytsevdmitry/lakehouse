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

import org.yarina.client.api.dto.configs.DagEdgeDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetLineageDTO;
import org.yarina.config.entities.dataset.DataSetSource;
import org.yarina.config.repository.dataset.DataSetSourceRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class DataSetLineageService {

    private final DataSetSourceRepository dataSetSourceRepository;

    public DataSetLineageService(DataSetSourceRepository dataSetSourceRepository) {
        this.dataSetSourceRepository = dataSetSourceRepository;
    }

    public DataSetLineageDTO findLineage(String dataSetKeyName) {
        return findLineage(dataSetKeyName, null, null);
    }

    /**
     * Builds the directed lineage cone of {@code dataSetKeyName}: one upstream BFS
     * that only follows {@code source -> current} edges and one downstream BFS that
     * only follows {@code current -> receiver} edges. Keeping the two traversals
     * separate prevents leaking into parallel branches of the graph.
     *
     * @param dataSetKeyName   key name of the target data set
     * @param upstreamDepth    maximum source hops ({@code null}: unlimited, {@code 0}: disabled)
     * @param downstreamDepth  maximum receiver hops ({@code null}: unlimited, {@code 0}: disabled)
     */
    public DataSetLineageDTO findLineage(String dataSetKeyName, Integer upstreamDepth, Integer downstreamDepth) {
        List<String> vertices = new ArrayList<>();
        List<DagEdgeDTO> edges = new ArrayList<>();
        if (dataSetKeyName == null) {
            return buildResult(vertices, edges);
        }

        Set<String> visitedVertices = new HashSet<>();
        Set<String> visitedEdges = new HashSet<>();
        addVertex(vertices, visitedVertices, dataSetKeyName);

        if (upstreamDepth == null || upstreamDepth > 0) {
            traverseUpstream(dataSetKeyName, upstreamDepth, vertices, visitedVertices, edges, visitedEdges);
        }
        if (downstreamDepth == null || downstreamDepth > 0) {
            traverseDownstream(dataSetKeyName, downstreamDepth, vertices, visitedVertices, edges, visitedEdges);
        }

        return buildResult(vertices, edges);
    }

    private void traverseUpstream(String target, Integer maxDepth, List<String> vertices,
                                  Set<String> visitedVertices, List<DagEdgeDTO> edges, Set<String> visitedEdges) {
        Set<String> visited = new HashSet<>();
        visited.add(target);
        Deque<LevelNode> queue = new ArrayDeque<>();
        queue.add(new LevelNode(target, 0));

        while (!queue.isEmpty()) {
            LevelNode current = queue.poll();
            if (maxDepth != null && current.level() >= maxDepth) {
                continue;
            }
            int nextLevel = current.level() + 1;
            for (DataSetSource dataSetSource : dataSetSourceRepository.findByDataSetKeyName(current.key())) {
                if (dataSetSource.getSource() == null) {
                    continue;
                }
                String source = dataSetSource.getSource().getKeyName();
                addEdge(edges, visitedEdges, source, current.key());
                if (source != null && visited.add(source)) {
                    addVertex(vertices, visitedVertices, source);
                    queue.add(new LevelNode(source, nextLevel));
                }
            }
        }
    }

    private void traverseDownstream(String target, Integer maxDepth, List<String> vertices,
                                    Set<String> visitedVertices, List<DagEdgeDTO> edges, Set<String> visitedEdges) {
        Set<String> visited = new HashSet<>();
        visited.add(target);
        Deque<LevelNode> queue = new ArrayDeque<>();
        queue.add(new LevelNode(target, 0));

        while (!queue.isEmpty()) {
            LevelNode current = queue.poll();
            if (maxDepth != null && current.level() >= maxDepth) {
                continue;
            }
            int nextLevel = current.level() + 1;
            for (DataSetSource dataSetSource : dataSetSourceRepository.findBySourceKeyName(current.key())) {
                if (dataSetSource.getDataSet() == null) {
                    continue;
                }
                String receiver = dataSetSource.getDataSet().getKeyName();
                addEdge(edges, visitedEdges, current.key(), receiver);
                if (receiver != null && visited.add(receiver)) {
                    addVertex(vertices, visitedVertices, receiver);
                    queue.add(new LevelNode(receiver, nextLevel));
                }
            }
        }
    }

    private record LevelNode(String key, int level) {
    }

    private boolean addVertex(List<String> vertices, Set<String> visited, String vertex) {
        if (vertex != null && visited.add(vertex)) {
            vertices.add(vertex);
            return true;
        }
        return false;
    }

    private void addEdge(List<DagEdgeDTO> edges, Set<String> visitedEdges, String from, String to) {
        if (from == null || to == null || !visitedEdges.add(from + ">" + to)) {
            return;
        }
        DagEdgeDTO edge = new DagEdgeDTO();
        edge.setFrom(from);
        edge.setTo(to);
        edges.add(edge);
    }

    private DataSetLineageDTO buildResult(List<String> vertices, List<DagEdgeDTO> edges) {
        DataSetLineageDTO result = new DataSetLineageDTO();
        result.setVertices(vertices);
        result.setEdges(edges);
        return result;
    }
}
