package com.finalYear.smartClassRoom.service.impl;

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
import com.finalYear.smartClassRoom.service.StudentImportService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class StudentImportServiceImpl implements StudentImportService {

    private final StudentRepository studentRepository;
    private final UserRepository userRepository;
    private final DepartmentRepository departmentRepository;
    private final SemesterRepository semesterRepository;
    private final ClassroomAutoAssignService classroomAutoAssignService;

    public static final String[] TEMPLATE_HEADERS = {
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

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern PHONE_PATTERN = Pattern.compile("^[0-9+\\-\\s()]{7,15}$");
    private static final DateTimeFormatter DOB_FORMATTER = DateTimeFormatter.ofPattern("dd-MM-yyyy");

    @Override
    @Transactional(readOnly = true)
    public StudentImportResult previewExcel(MultipartFile file) {
        return parseAndValidate(file, false, null);
    }

    @Override
    @Transactional
    public StudentImportResult importFromExcel(MultipartFile file, User importedBy) {
        return parseAndValidate(file, true, importedBy);
    }

    private StudentImportResult parseAndValidate(MultipartFile file, boolean doPersist, User importedBy) {
        StudentImportResult result = StudentImportResult.builder()
                .totalRows(0)
                .imported(0)
                .skipped(0)
                .failed(0)
                .errors(new ArrayList<>())
                .rows(new ArrayList<>())
                .canImport(true)
                .build();

        if (file == null || file.isEmpty()) {
            result.getErrors().add("The uploaded file is empty.");
            result.setCanImport(false);
            return result;
        }

        try (Workbook workbook = WorkbookFactory.create(file.getInputStream())) {
            Sheet sheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;
            if (sheet == null) {
                result.getErrors().add("No worksheet found in the Excel workbook.");
                result.setCanImport(false);
                return result;
            }

            // Find Header Row
            Row headerRow = sheet.getRow(0);
            if (headerRow == null) {
                result.getErrors().add("The Excel file does not have a header row.");
                result.setCanImport(false);
                return result;
            }

            Map<String, Integer> colMap = mapHeaders(headerRow);
            List<String> missingCols = findMissingColumns(colMap);
            if (!missingCols.isEmpty()) {
                result.getErrors().add("Missing required columns: " + String.join(", ", missingCols));
                result.setCanImport(false);
                return result;
            }

            Set<String> seenRollNumbersInFile = new HashSet<>();
            Set<String> seenEmailsInFile = new HashSet<>();
            List<Student> studentsToSave = new ArrayList<>();

            int lastRow = sheet.getLastRowNum();
            for (int r = 1; r <= lastRow; r++) {
                Row row = sheet.getRow(r);
                if (row == null || isRowEmpty(row)) {
                    continue;
                }

                int rowNum = r + 1; // 1-based display
                result.setTotalRows(result.getTotalRows() + 1);

                String firstName = getCellValue(row.getCell(colMap.get("First Name"))).trim();
                String lastName = getCellValue(row.getCell(colMap.get("Last Name"))).trim();
                String email = getCellValue(row.getCell(colMap.get("Email"))).trim().toLowerCase();
                String rollNumber = getCellValue(row.getCell(colMap.get("Roll Number"))).trim().toUpperCase();
                String phone = getCellValue(row.getCell(colMap.get("Phone"))).trim();
                String deptName = getCellValue(row.getCell(colMap.get("Department"))).trim();
                String semVal = getCellValue(row.getCell(colMap.get("Semester"))).trim();
                String dobVal = getCellValue(row.getCell(colMap.get("Date of Birth (dd-MM-yyyy)"))).trim();
                String guardianName = getCellValue(row.getCell(colMap.get("Guardian Name"))).trim();
                String guardianPhone = getCellValue(row.getCell(colMap.get("Guardian Phone"))).trim();
                String address = getCellValue(row.getCell(colMap.get("Address"))).trim();

                StudentImportRow rowDto = StudentImportRow.builder()
                        .rowNumber(rowNum)
                        .firstName(firstName)
                        .lastName(lastName)
                        .email(email)
                        .rollNumber(rollNumber)
                        .phone(phone)
                        .department(deptName)
                        .semester(semVal)
                        .dateOfBirth(dobVal)
                        .guardianName(guardianName)
                        .guardianPhone(guardianPhone)
                        .address(address)
                        .valid(true)
                        .validationErrors(new ArrayList<>())
                        .build();

                // Validate Required Fields
                if (firstName.isEmpty()) {
                    rowDto.getValidationErrors().add("First Name is required");
                }
                if (lastName.isEmpty()) {
                    rowDto.getValidationErrors().add("Last Name is required");
                }
                if (email.isEmpty()) {
                    rowDto.getValidationErrors().add("Email is required");
                } else if (!EMAIL_PATTERN.matcher(email).matches()) {
                    rowDto.getValidationErrors().add("Invalid email format (" + email + ")");
                } else if (seenEmailsInFile.contains(email)) {
                    rowDto.getValidationErrors().add("Duplicate email in this Excel file (" + email + ")");
                } else if (userRepository.existsByEmail(email)) {
                    rowDto.getValidationErrors().add("Email already registered in system (" + email + ")");
                }
                seenEmailsInFile.add(email);

                if (rollNumber.isEmpty()) {
                    rowDto.getValidationErrors().add("Roll Number is required");
                } else if (seenRollNumbersInFile.contains(rollNumber)) {
                    rowDto.getValidationErrors().add("Duplicate roll number in this Excel file (" + rollNumber + ")");
                } else if (studentRepository.existsByRollNumber(rollNumber)) {
                    rowDto.getValidationErrors().add("Roll Number already exists in database (" + rollNumber + ")");
                }
                seenRollNumbersInFile.add(rollNumber);

                if (!phone.isEmpty() && !PHONE_PATTERN.matcher(phone).matches()) {
                    rowDto.getValidationErrors().add("Invalid phone number (" + phone + ")");
                }
                if (!guardianPhone.isEmpty() && !PHONE_PATTERN.matcher(guardianPhone).matches()) {
                    rowDto.getValidationErrors().add("Invalid guardian phone (" + guardianPhone + ")");
                }

                // Match Department
                Department department = null;
                if (deptName.isEmpty()) {
                    rowDto.getValidationErrors().add("Department is required");
                } else {
                    department = findDepartment(deptName);
                    if (department == null) {
                        rowDto.getValidationErrors().add("Department '" + deptName + "' does not exist");
                    }
                }

                // Match Semester
                Semester semester = null;
                if (semVal.isEmpty()) {
                    rowDto.getValidationErrors().add("Semester is required");
                } else if (department != null) {
                    semester = findSemester(department, semVal);
                    if (semester == null) {
                        rowDto.getValidationErrors().add("Semester '" + semVal + "' does not exist under department '" + department.getName() + "'");
                    }
                }

                // Parse Date of Birth
                LocalDate dob = null;
                if (!dobVal.isEmpty()) {
                    try {
                        dob = LocalDate.parse(dobVal, DOB_FORMATTER);
                    } catch (DateTimeParseException ex) {
                        rowDto.getValidationErrors().add("Invalid Date of Birth format '" + dobVal + "'. Use dd-MM-yyyy");
                    }
                }

                if (!rowDto.getValidationErrors().isEmpty()) {
                    rowDto.setValid(false);
                    result.setFailed(result.getFailed() + 1);
                    for (String err : rowDto.getValidationErrors()) {
                        result.getErrors().add("Row " + rowNum + " (" + (rollNumber.isEmpty() ? "No Roll" : rollNumber) + "): " + err);
                    }
                } else {
                    if (doPersist && department != null && semester != null) {
                        Student s = Student.builder()
                                .firstName(firstName)
                                .lastName(lastName)
                                .rollNumber(rollNumber)
                                .officialEmail(email)
                                .phone(phone.isEmpty() ? null : phone)
                                .department(department)
                                .semester(semester)
                                .dateOfBirth(dob)
                                .guardianName(guardianName.isEmpty() ? null : guardianName)
                                .guardianPhone(guardianPhone.isEmpty() ? null : guardianPhone)
                                .address(address.isEmpty() ? null : address)
                                .registrationStatus(Student.RegistrationStatus.NOT_REGISTERED)
                                .active(true)
                                .build();

                        // Auto-assign classroom
                        try {
                            s.setClassroom(classroomAutoAssignService.assignClassroom(department));
                        } catch (Exception ex) {
                            log.warn("Classroom auto-assign failed for {}: {}", rollNumber, ex.getMessage());
                        }

                        studentsToSave.add(s);
                    } else if (!doPersist) {
                        result.setImported(result.getImported() + 1);
                    }
                }

                result.getRows().add(rowDto);
            }

            if (doPersist) {
                if (!studentsToSave.isEmpty()) {
                    studentRepository.saveAll(studentsToSave);
                    result.setImported(studentsToSave.size());
                    log.info("Batch imported {} students successfully.", studentsToSave.size());
                }
            }

            if (result.getFailed() > 0) {
                result.setCanImport(false);
            }

        } catch (Exception e) {
            log.error("Failed to parse Excel file", e);
            result.getErrors().add("Error processing Excel file: " + e.getMessage());
            result.setCanImport(false);
        }

        return result;
    }

    private Department findDepartment(String deptName) {
        String clean = deptName.trim();
        Optional<Department> opt = departmentRepository.findByName(clean);
        if (opt.isPresent()) return opt.get();
        opt = departmentRepository.findByCode(clean);
        if (opt.isPresent()) return opt.get();

        // Case-insensitive search across all departments
        List<Department> all = departmentRepository.findAll();
        for (Department d : all) {
            if (d.getName().equalsIgnoreCase(clean) || (d.getCode() != null && d.getCode().equalsIgnoreCase(clean))) {
                return d;
            }
        }
        return null;
    }

    private Semester findSemester(Department dept, String semVal) {
        String clean = semVal.trim();
        Integer semNum = null;
        try {
            semNum = Integer.parseInt(clean);
        } catch (NumberFormatException ignored) {
            // e.g. "Semester 1", "Sem 1"
            String digits = clean.replaceAll("\\D+", "");
            if (!digits.isEmpty()) {
                semNum = Integer.parseInt(digits);
            }
        }

        List<Semester> deptSemesters = semesterRepository.findByDepartment(dept);
        for (Semester s : deptSemesters) {
            if (semNum != null && Objects.equals(s.getNumber(), semNum)) {
                return s;
            }
            if (s.getName() != null && (s.getName().equalsIgnoreCase(clean) || s.getName().equalsIgnoreCase("Semester " + clean))) {
                return s;
            }
        }
        return null;
    }

    private Map<String, Integer> mapHeaders(Row headerRow) {
        Map<String, Integer> map = new HashMap<>();
        for (Cell cell : headerRow) {
            String val = getCellValue(cell).trim();
            for (String expected : TEMPLATE_HEADERS) {
                if (val.equalsIgnoreCase(expected)) {
                    map.put(expected, cell.getColumnIndex());
                    break;
                }
                // Handle clean aliases
                if (expected.startsWith("Date of Birth") && val.toLowerCase().startsWith("date of birth")) {
                    map.put(expected, cell.getColumnIndex());
                    break;
                }
            }
        }
        return map;
    }

    private List<String> findMissingColumns(Map<String, Integer> colMap) {
        List<String> missing = new ArrayList<>();
        for (String h : TEMPLATE_HEADERS) {
            if (!colMap.containsKey(h)) {
                missing.add(h);
            }
        }
        return missing;
    }

    private boolean isRowEmpty(Row row) {
        for (Cell cell : row) {
            if (cell != null && cell.getCellType() != CellType.BLANK && !getCellValue(cell).trim().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public byte[] generateExcelTemplate() {
        try (Workbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet("Students");

            // Create Styles
            Font headerFont = workbook.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.WHITE.getIndex());
            headerFont.setFontHeightInPoints((short) 11);

            CellStyle headerStyle = workbook.createCellStyle();
            headerStyle.setFont(headerFont);
            headerStyle.setFillForegroundColor(IndexedColors.ROYAL_BLUE.getIndex());
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerStyle.setAlignment(HorizontalAlignment.CENTER);
            headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);

            // Sample Data Style
            CellStyle sampleStyle = workbook.createCellStyle();
            DataFormat format = workbook.createDataFormat();
            sampleStyle.setDataFormat(format.getFormat("@")); // text

            Row headerRow = sheet.createRow(0);
            headerRow.setHeightInPoints(26);

            for (int i = 0; i < TEMPLATE_HEADERS.length; i++) {
                Cell cell = headerRow.createCell(i);
                cell.setCellValue(TEMPLATE_HEADERS[i]);
                cell.setCellStyle(headerStyle);
            }

            // Sample Rows matching Neon database departments/semesters
            List<Department> depts = departmentRepository.findAll();
            String sampleDept = !depts.isEmpty() ? depts.get(0).getName() : "Computer Science and Engineering";

            String[][] samples = {
                    {"Rahul", "Sharma", "rahul.sharma@college.edu", "23FE1A0501", "9876543210", sampleDept, "1", "15-08-2004", "Ramesh Sharma", "9876543200", "Plot 12, Gandhi Nagar, Vijayawada"},
                    {"Sneha", "Patel", "sneha.patel@college.edu", "23FE1A0502", "9876543211", sampleDept, "1", "22-11-2004", "Suresh Patel", "9876543201", "Flat 4B, Green Towers, Guntur"}
            };

            for (int r = 0; r < samples.length; r++) {
                Row row = sheet.createRow(r + 1);
                for (int c = 0; c < samples[r].length; c++) {
                    Cell cell = row.createCell(c);
                    cell.setCellValue(samples[r][c]);
                    cell.setCellStyle(sampleStyle);
                }
            }

            for (int i = 0; i < TEMPLATE_HEADERS.length; i++) {
                sheet.autoSizeColumn(i);
                int currentWidth = sheet.getColumnWidth(i);
                sheet.setColumnWidth(i, Math.max(currentWidth + 1000, 4200));
            }

            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            workbook.write(outputStream);
            return outputStream.toByteArray();
        } catch (IOException e) {
            log.error("Failed to generate Excel template", e);
            throw new RuntimeException("Failed to generate Excel template", e);
        }
    }

    @Override
    public byte[] generateErrorReport(StudentImportResult result) {
        try (Workbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet("Import Errors");

            Font headerFont = workbook.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.WHITE.getIndex());

            CellStyle headerStyle = workbook.createCellStyle();
            headerStyle.setFont(headerFont);
            headerStyle.setFillForegroundColor(IndexedColors.DARK_RED.getIndex());
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            Row headerRow = sheet.createRow(0);
            String[] headers = {"Row #", "Roll Number", "Student Name", "Error Reason"};
            for (int i = 0; i < headers.length; i++) {
                Cell c = headerRow.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(headerStyle);
            }

            int rowIdx = 1;
            for (StudentImportRow r : result.getRows()) {
                if (!r.isValid()) {
                    Row row = sheet.createRow(rowIdx++);
                    row.createCell(0).setCellValue(r.getRowNumber());
                    row.createCell(1).setCellValue(r.getRollNumber() != null ? r.getRollNumber() : "");
                    row.createCell(2).setCellValue((r.getFirstName() != null ? r.getFirstName() : "") + " " + (r.getLastName() != null ? r.getLastName() : ""));
                    row.createCell(3).setCellValue(String.join("; ", r.getValidationErrors()));
                }
            }

            for (int i = 0; i < headers.length; i++) {
                sheet.autoSizeColumn(i);
                sheet.setColumnWidth(i, sheet.getColumnWidth(i) + 1200);
            }

            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            workbook.write(outputStream);
            return outputStream.toByteArray();
        } catch (IOException e) {
            log.error("Failed to generate error report", e);
            throw new RuntimeException("Failed to generate error report", e);
        }
    }

    private String getCellValue(Cell cell) {
        if (cell == null) {
            return "";
        }
        return switch (cell.getCellType()) {
            case STRING -> cell.getStringCellValue();
            case NUMERIC -> {
                if (DateUtil.isCellDateFormatted(cell)) {
                    yield cell.getLocalDateTimeCellValue().format(DateTimeFormatter.ofPattern("dd-MM-yyyy"));
                }
                // Handle phone or integer numbers cleanly without scientific notation
                double num = cell.getNumericCellValue();
                if (num == (long) num) {
                    yield String.valueOf((long) num);
                }
                yield String.valueOf(num);
            }
            case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
            default -> "";
        };
    }
}
