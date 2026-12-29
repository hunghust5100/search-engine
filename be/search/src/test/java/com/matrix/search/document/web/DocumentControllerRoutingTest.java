package com.matrix.search.document.web;

import com.matrix.search.document.cleaner.HtmlCleaner;
import com.matrix.search.document.dto.DocumentStatsResponse;
import com.matrix.search.document.repository.WebDocumentRepository;
import com.matrix.search.document.service.DocumentServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DocumentControllerRoutingTest {

    private DocumentServiceImpl documentService;
    private WebDocumentRepository repository;
    private HtmlCleaner htmlCleaner;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        documentService = mock(DocumentServiceImpl.class);
        repository = mock(WebDocumentRepository.class);
        htmlCleaner = mock(HtmlCleaner.class);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new DocumentController(documentService, repository, htmlCleaner))
                .build();
    }

    @Test
    void statsRouteIsNotCapturedByDocumentIdMapping() throws Exception {
        when(documentService.getStats()).thenReturn(DocumentStatsResponse.builder()
                .totalDocuments(2)
                .indexedDocuments(1)
                .unindexedDocuments(1)
                .contentBytes(42)
                .domains(List.of(new DocumentStatsResponse.DomainStats("hust.edu.vn", 2, 42)))
                .build());

        mockMvc.perform(get("/api/documents/stats"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.totalDocuments").value(2))
                .andExpect(jsonPath("$.indexedDocuments").value(1))
                .andExpect(jsonPath("$.unindexedDocuments").value(1))
                .andExpect(jsonPath("$.contentBytes").value(42));

        verify(documentService).getStats();
        verifyNoInteractions(repository);
    }

    @Test
    void numericDocumentIdStillResolvesToDetailRoute() throws Exception {
        when(documentService.findById(7L)).thenReturn(java.util.Optional.empty());

        mockMvc.perform(get("/api/documents/7"))
                .andExpect(status().isNotFound());
    }
}
