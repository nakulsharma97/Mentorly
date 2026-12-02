package com.mentorly.files;

import com.mentorly.config.EndpointRateLimitFilter;
import com.mentorly.config.JwtAuthenticationFilter;
import com.mentorly.config.MaintenanceModeFilter;
import com.mentorly.config.RequestTraceFilter;
import com.mentorly.user.User;
import com.mentorly.user.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(FileUploadController.class)
@AutoConfigureMockMvc(addFilters = false)
class FileUploadControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JwtAuthenticationFilter jwtAuthenticationFilter;
    @MockitoBean
    private EndpointRateLimitFilter endpointRateLimitFilter;
    @MockitoBean
    private RequestTraceFilter requestTraceFilter;
    @MockitoBean
    private MaintenanceModeFilter maintenanceModeFilter;
    @MockitoBean
    private UserDetailsService userDetailsService;
    @MockitoBean
    private com.mentorly.auth.OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;
    @MockitoBean
    private com.mentorly.auth.OAuth2LoginFailureHandler oAuth2LoginFailureHandler;
    @MockitoBean
    private ClientRegistrationRepository clientRegistrationRepository;
    @MockitoBean
    private StoredFileService storedFileService;

    private User user;

    @BeforeEach
    void setUp() {
        user = new User();
        user.setId(1L);
        user.setEmail("learner@test.com");
        user.setRole(UserRole.LEARNER);
        user.setEnabled(true);

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
        SecurityContextHolder.setContext(context);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void upload_rejectsSvgFile() throws Exception {
        MockMultipartFile svg = new MockMultipartFile(
                "file",
                "evil.svg",
                "image/svg+xml",
                "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".getBytes());

        mockMvc.perform(multipart("/api/v1/files/upload").file(svg))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value("File type not allowed"));
    }

    @Test
    void upload_rejectsSvgViaContentTypeSpoof() throws Exception {
        // Even with a benign-looking extension, an SVG content-type must be rejected.
        MockMultipartFile svg = new MockMultipartFile(
                "file",
                "photo.png",
                "image/svg+xml",
                "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".getBytes());

        mockMvc.perform(multipart("/api/v1/files/upload").file(svg))
                .andExpect(status().isBadRequest());
    }

    @Test
    void upload_rejectsExecutableExtension() throws Exception {
        MockMultipartFile exe = new MockMultipartFile(
                "file",
                "payload.exe",
                MediaType.APPLICATION_OCTET_STREAM_VALUE,
                "MZ".getBytes());

        mockMvc.perform(multipart("/api/v1/files/upload").file(exe))
                .andExpect(status().isBadRequest());
    }

    @Test
    void upload_rejectsSvgContentTypeWithCharsetParameter() throws Exception {
        // Parameters on the declared type must be stripped before the allowlist
        // check, so "; charset=utf-8" cannot smuggle SVG past it.
        MockMultipartFile svg = new MockMultipartFile(
                "file",
                "x.png",
                "image/svg+xml; charset=utf-8",
                "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".getBytes());

        mockMvc.perform(multipart("/api/v1/files/upload").file(svg))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error").value("File type not allowed"));
    }

    @Test
    void upload_rejectsSvgBytesDeclaredAsPng() throws Exception {
        // Spoofing a harmless content type is not enough: the bytes must match.
        MockMultipartFile svg = new MockMultipartFile(
                "file",
                "x.png",
                "image/png",
                "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".getBytes());

        mockMvc.perform(multipart("/api/v1/files/upload").file(svg))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.error")
                        .value("Image content does not match declared type"));
    }

    @Test
    void download_servesSandboxCspAndAttachmentDisposition(@TempDir Path tempDir) throws Exception {
        StoredFile storedFile = new StoredFile();
        storedFile.setId(9L);
        storedFile.setOriginalName("notes.html");
        storedFile.setContentType("text/html");
        Path onDisk = tempDir.resolve("notes.html");
        Files.writeString(onDisk, "<script>alert(1)</script>");

        when(storedFileService.loadAuthorized(eq(9L), any())).thenReturn(storedFile);
        when(storedFileService.resolvePath(storedFile)).thenReturn(onDisk);

        mockMvc.perform(get("/api/v1/files/9/content"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy",
                        "sandbox; default-src 'none'"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Disposition",
                        containsString("attachment")));
    }

    @Test
    void upload_rejectsUnAuthenticatedRequest() throws Exception {
        SecurityContextHolder.clearContext();

        MockMultipartFile png = new MockMultipartFile(
                "file",
                "image.png",
                "image/png",
                new byte[]{1, 2, 3});

        mockMvc.perform(multipart("/api/v1/files/upload").file(png))
                .andExpect(status().isForbidden());
    }
}
