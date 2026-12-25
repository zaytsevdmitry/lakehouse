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

package org.yarina.ui.modeller.controller;

import org.yarina.ui.modeller.dto.CreateFileRequest;
import org.yarina.ui.modeller.dto.DirectoryRequest;
import org.yarina.ui.modeller.dto.FileContentResponse;
import org.yarina.ui.modeller.dto.MoveDirectoryRequest;
import org.yarina.ui.modeller.dto.MoveFileRequest;
import org.yarina.ui.modeller.dto.RenameFileRequest;
import org.yarina.ui.modeller.dto.SaveFileRequest;
import org.yarina.ui.modeller.dto.TreeResponse;
import org.yarina.ui.modeller.service.EditorService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * File-level CRUD inside a workspace.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}")
public class EditorController {

    private final EditorService editor;

    public EditorController(EditorService editor) {
        this.editor = editor;
    }

    @GetMapping("/tree")
    public List<TreeResponse> tree(@PathVariable String workspaceId, Authentication authentication) {
        return editor.tree(workspaceId, authentication);
    }

    @GetMapping("/lineage/sources")
    public List<FileContentResponse> lineageSources(@PathVariable String workspaceId,
                                                    @RequestParam("keyName") String keyName,
                                                    @RequestParam(required = false) Integer depth,
                                                    Authentication authentication) {
        return editor.lineageSources(workspaceId, keyName, depth, authentication);
    }

    @GetMapping("/lineage/receivers")
    public List<FileContentResponse> lineageReceivers(@PathVariable String workspaceId,
                                                      @RequestParam("keyName") String keyName,
                                                      @RequestParam(required = false) Integer depth,
                                                      Authentication authentication) {
        return editor.lineageReceivers(workspaceId, keyName, depth, authentication);
    }

    @PostMapping("/files")
    public ResponseEntity<FileContentResponse> createFile(@PathVariable String workspaceId,
                                                          @RequestBody CreateFileRequest request,
                                                          Authentication authentication) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(editor.createFile(workspaceId, request, authentication));
    }

    @GetMapping("/files/{*path}")
    public FileContentResponse readFile(@PathVariable String workspaceId,
                                        @PathVariable String path,
                                        Authentication authentication) {
        return editor.readFile(workspaceId, path, authentication);
    }

    @PutMapping("/files/{*path}")
    public FileContentResponse saveFile(@PathVariable String workspaceId,
                                        @PathVariable String path,
                                        @RequestBody SaveFileRequest request,
                                        Authentication authentication) {
        return editor.saveFile(workspaceId, path, request, authentication);
    }

    @PostMapping("/files/rename")
    public FileContentResponse renameFile(@PathVariable String workspaceId,
                                          @RequestBody RenameFileRequest request,
                                          Authentication authentication) {
        return editor.renameFile(workspaceId, request, authentication);
    }

    @PostMapping("/files/move")
    public FileContentResponse moveFile(@PathVariable String workspaceId,
                                        @RequestBody MoveFileRequest request,
                                        Authentication authentication) {
        return editor.moveFile(workspaceId, request, authentication);
    }

    @GetMapping("/dirs")
    public List<String> dirs(@PathVariable String workspaceId, Authentication authentication) {
        return editor.listDirectories(workspaceId, authentication);
    }

    @PostMapping("/dirs")
    public ResponseEntity<Void> createDirectory(@PathVariable String workspaceId,
                                                @RequestBody DirectoryRequest request,
                                                Authentication authentication) {
        editor.createDirectory(workspaceId, request, authentication);
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @PostMapping("/dirs/move")
    public ResponseEntity<Void> moveDirectory(@PathVariable String workspaceId,
                                              @RequestBody MoveDirectoryRequest request,
                                              Authentication authentication) {
        editor.moveDirectory(workspaceId, request, authentication);
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/dirs/{*path}")
    public ResponseEntity<Void> deleteDirectory(@PathVariable String workspaceId,
                                                @PathVariable String path,
                                                Authentication authentication) {
        editor.deleteDirectory(workspaceId, path, authentication);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/files/{*path}")
    public ResponseEntity<Void> deleteFile(@PathVariable String workspaceId,
                                           @PathVariable String path,
                                           Authentication authentication) {
        editor.deleteFile(workspaceId, path, authentication);
        return ResponseEntity.noContent().build();
    }
}