package com.finalYear.smartClassRoom.service;

import com.finalYear.smartClassRoom.dto.request.StudentImportRow;
import com.finalYear.smartClassRoom.dto.response.StudentImportResult;
import com.finalYear.smartClassRoom.entity.Department;
import com.finalYear.smartClassRoom.entity.Semester;
import com.finalYear.smartClassRoom.entity.Student;
import com.finalYear.smartClassRoom.entity.User;
import com.finalYear.smartClassRoom.repository.DepartmentRepository;
import com.finalYear.smartClassRoom.repository.SemesterRepository;
import com.finalYear.smartClassRoom.repository.StudentRepository;
import com.finalYear.smartClassRoom.repository.UserRepository;
import com.finalYear.smartClassRoom.service.impl.ClassroomAutoAssignService;
import com.finalYear.smartClassRoom.service.impl.StudentImportServiceImpl;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class StudentImportServiceTest {

    @Mock
    private StudentRepository studentRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private DepartmentRepository departmentRepository;

    @Mock
    private SemesterRepository semesterRepository;

    @Mock
    private ClassroomAutoAssignService classroomAutoAssignService;

    @InjectMocks
    private StudentImportServiceImpl studentImportService;

    private Department deptCSE;
    private Semester sem3;

    @BeforeEach
    void setUp() {
        deptCSE = new Department();
        deptCSE.setId(1L);
        deptCSE.setName("Computer Science and Engineering");
        deptCSE.setCode("CSE");

        sem3 = new Semester();
        sem3.setId(3L);
        sem3.setName("Semester 3");
        sem3.setNumber(3);
    }

    @Test
    void testGenerateExcelTemplateAndHeaderOrder() throws Exception {
        byte[] templateBytes = studentImportService.generateExcelTemplate();
        assertNotNull(templateBytes);
        assertTrue(templateBytes.length > 0);

        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(templateBytes))) {
            Sheet sheet = workbook.getSheet("Students");
            assertNotNull(sheet, "Worksheet 'Students' should exist");
            Row headerRow = sheet.getRow(0);
            assertNotNull(headerRow, "Header row must exist");

            String[] expectedHeaders = {
                "First Name",
                "Last Name",
                "Email",
                "Roll Number",
                "Phone",
                "Department",
                "Semester",
                "Date of Birth (dd-MM-yyyy)",
                "Guardian Name",
                "Guardian Phone",
                "Address"
            };

            assertEquals(expectedHeaders.length, headerRow.getLastCellNum());
            for (int i = 0; i < expectedHeaders.length; i++) {
                assertEquals(expectedHeaders[i], headerRow.getCell(i).getStringCellValue().trim());
            }

            // Check sample row (Row index 1)
            Row sampleRow = sheet.getRow(1);
            assertNotNull(sampleRow, "Sample row should exist");
            assertEquals("Rahul", sampleRow.getCell(0).getStringCellValue());
            assertEquals("Sharma", sampleRow.getCell(1).getStringCellValue());
            assertEquals("23FE1A0501", sampleRow.getCell(3).getStringCellValue());
        }
    }

    @Test
    void testPreviewAndImportValidExcel() throws Exception {
        // Build Excel with 2 rows: one for CSE / Semester 3, one for CSE / Semester 3
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet s = wb.createSheet("Students");
            Row h = s.createRow(0);
            String[] headers = {
                "First Name", "Last Name", "Email", "Roll Number", "Phone",
                "Department", "Semester", "Date of Birth (dd-MM-yyyy)",
                "Guardian Name", "Guardian Phone", "Address"
            };
            for (int i = 0; i < headers.length; i++) {
                h.createCell(i).setCellValue(headers[i]);
            }

            Row r1 = s.createRow(1);
            r1.createCell(0).setCellValue("Aman");
            r1.createCell(1).setCellValue("Verma");
            r1.createCell(2).setCellValue("aman.verma@example.com");
            r1.createCell(3).setCellValue("23FE1A0599");
            r1.createCell(4).setCellValue("9876543210");
            r1.createCell(5).setCellValue("CSE");
            r1.createCell(6).setCellValue("3");
            r1.createCell(7).setCellValue("15-08-2003");
            r1.createCell(8).setCellValue("Mr. Verma");
            r1.createCell(9).setCellValue("9876543211");
            r1.createCell(10).setCellValue("Flat 101, Green View");

            wb.write(out);
        }

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "students_valid.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            out.toByteArray()
        );

        when(departmentRepository.findByName("CSE")).thenReturn(Optional.of(deptCSE));
        when(semesterRepository.findByDepartment(deptCSE)).thenReturn(List.of(sem3));
        when(userRepository.existsByEmail("aman.verma@example.com")).thenReturn(false);
        when(studentRepository.existsByRollNumber("23FE1A0599")).thenReturn(false);

        // Preview test
        StudentImportResult preview = studentImportService.previewExcel(file);
        assertNotNull(preview);
        if (!preview.getErrors().isEmpty()) {
            fail("Preview had validation errors: " + preview.getErrors());
        }
        assertEquals(1, preview.getTotalRows());
        assertEquals(1, preview.getImported(), "Valid rows count in preview");
        assertEquals(0, preview.getFailed(), "Failed rows count in preview");
        assertTrue(preview.isCanImport());
        assertNotNull(preview.getRows());
        assertEquals(1, preview.getRows().size());

        StudentImportRow row = preview.getRows().get(0);
        assertTrue(row.isValid());
        assertEquals("Aman", row.getFirstName());
        assertEquals("23FE1A0599", row.getRollNumber());

        // Import test
        when(studentRepository.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));

        User adminUser = new User();
        adminUser.setEmail("admin@smartclassroom.edu");

        StudentImportResult importResult = studentImportService.importFromExcel(file, adminUser);
        assertEquals(1, importResult.getImported());
        assertEquals(0, importResult.getFailed());
        verify(studentRepository, times(1)).saveAll(any());
        verify(classroomAutoAssignService, times(1)).assignClassroom(deptCSE);
    }

    @Test
    void testValidationErrorsForInvalidData() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet s = wb.createSheet("Students");
            Row h = s.createRow(0);
            String[] headers = {
                "First Name", "Last Name", "Email", "Roll Number", "Phone",
                "Department", "Semester", "Date of Birth (dd-MM-yyyy)",
                "Guardian Name", "Guardian Phone", "Address"
            };
            for (int i = 0; i < headers.length; i++) {
                h.createCell(i).setCellValue(headers[i]);
            }

            // Row 1: Missing First Name, Invalid Email, Unknown Dept
            Row r1 = s.createRow(1);
            r1.createCell(0).setCellValue("");
            r1.createCell(1).setCellValue("Kumar");
            r1.createCell(2).setCellValue("invalid-email");
            r1.createCell(3).setCellValue("23FE1A0588");
            r1.createCell(5).setCellValue("NON_EXISTENT_DEPT");
            r1.createCell(6).setCellValue("3");

            wb.write(out);
        }

        MockMultipartFile file = new MockMultipartFile(
            "file",
            "students_invalid.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            out.toByteArray()
        );

        when(departmentRepository.findByName("NON_EXISTENT_DEPT")).thenReturn(Optional.empty());
        when(departmentRepository.findByCode("NON_EXISTENT_DEPT")).thenReturn(Optional.empty());
        when(departmentRepository.findAll()).thenReturn(List.of(deptCSE));

        StudentImportResult preview = studentImportService.previewExcel(file);
        assertEquals(1, preview.getTotalRows());
        assertEquals(0, preview.getImported());
        assertEquals(1, preview.getFailed());
        assertFalse(preview.isCanImport());
        assertFalse(preview.getErrors().isEmpty());

        // Test Error Report Generation
        byte[] errorReport = studentImportService.generateErrorReport(preview);
        assertNotNull(errorReport);
        assertTrue(errorReport.length > 0);

        try (Workbook errWb = new XSSFWorkbook(new ByteArrayInputStream(errorReport))) {
            Sheet errSheet = errWb.getSheet("Import Errors");
            assertNotNull(errSheet);
            Row errRow = errSheet.getRow(1);
            assertNotNull(errRow);
            assertEquals(2, (int) errRow.getCell(0).getNumericCellValue());
            assertEquals("23FE1A0588", errRow.getCell(1).getStringCellValue());
        }
    }
}
