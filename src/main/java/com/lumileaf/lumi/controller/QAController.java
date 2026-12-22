package com.lumileaf.lumi.controller;

import com.lumileaf.lumi.model.*;
import com.lumileaf.lumi.repository.*;

import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import java.util.stream.Collectors;
import com.lumileaf.lumi.model.NotificationEvent;
import com.lumileaf.lumi.model.NotificationSeenMarker;
import com.lumileaf.lumi.repository.NotificationEventRepository;
import com.lumileaf.lumi.repository.NotificationSeenMarkerRepository;
import com.lumileaf.lumi.service.ContributionService;
// add this import near your other java.time imports
import java.time.LocalDateTime;
// Adjust the package if you saved it elsewhere

import com.lumileaf.lumi.model.Admin;
import com.lumileaf.lumi.repository.AdminRepository;
import com.lumileaf.lumi.service.PermissionService;
import com.lumileaf.lumi.util.BatchIdUtils;
import org.springframework.transaction.annotation.Transactional;
@Controller
public class QAController {

    private static final Logger logger = LoggerFactory.getLogger(QAController.class);
    @Autowired private ProductionBatchRepository productionRepo;
    @Autowired private NotificationEventRepository notificationRepo;
    @Autowired private NotificationSeenMarkerRepository notificationSeenRepo;
    @Autowired private BlendingRepository blendingRepo;
    @Autowired private RollingPointRepository rollingRepo;
    @Autowired private WitheringPointRepository witheringRepo;
    @Autowired private WaitingPointRepository waitingRepo;
    @Autowired private MassProductionRepository massProductionRepo;
    @Autowired private BlendBalanceRepository blendBalanceRepo;
    @Autowired private GradeTransactionRepository txRepo;
    @Autowired private StockProductionRepository stockProductionRepo;
    @Autowired private ContributionService contributionService;
    @Autowired private SupplierRepository supplierRepo;
    @Autowired private AdminRepository adminRepo;
    @Autowired private PermissionService permissionService;
    // Standardized global grade array for cross-endpoint key consistency
    private static final String[] ALL_GRADES = {
            "OP1", "OPA", "BOP1", "PEKOE", "BOP", "BOPF", "EB", "FFSP", "FFEXS", "BOP1A", "DUST", "BM", "BP", "REFUSE",
            "GT BOPF", "GT OP", "GT OPA"
    };
    // --------------------------------------------------
    // 1. QA DASHBOARD (UPDATED TO SHOW ALL GRADES)
    // --------------------------------------------------
    @GetMapping("/qa_dashboard")
    public String qaDashboard(HttpSession session, Model model) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        // Only consider batches that are APPROVED for production-derived stock
        List<ProductionBatch> approvedBatches = productionRepo.findAll().stream()
                .filter(b -> "APPROVED".equals(b.getStatus()))
                .collect(Collectors.toList());
        List<BlendBalance> remnants = blendBalanceRepo.findAll();
        List<GradeTransaction> transactions = txRepo.findAll();

        // Include StockProduction data
        List<StockProduction> stockProductions = stockProductionRepo.findAll();
        List<Map<String, Object>> gradesList = new ArrayList<>();

        Set<String> stockLotNumbers = stockProductions.stream()
                .filter(sp -> !"REJECTED".equals(sp.getStatus()))
                .map(StockProduction::getLotNumber)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        for (String grade : ALL_GRADES) {
            double freshStock = computeFreshStockForGrade(
                    grade, approvedBatches, stockProductions, transactions, stockLotNumbers);
            double remnantStock = computeRemnantStockForGrade(grade, remnants);

            // Unconditionally add every grade to the dashboard
            Map<String, Object> gradeData = new HashMap<>();
            gradeData.put("name", grade);
            gradeData.put("freshStock", round(freshStock));
            gradeData.put("remnantStock", round(remnantStock));
            gradeData.put("totalStock", round(freshStock + remnantStock));
            gradesList.add(gradeData);
        }

        model.addAttribute("gradesList", gradesList);
        return "qa_dashboard";
    }
    @GetMapping("/notifications")
    public String viewNotifications(HttpSession session, Model model) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";

        List<NotificationEvent> events = notificationRepo.findAllByOrderByIdDesc();
        model.addAttribute("events", events);

        // Mark everything as seen the moment this page is loaded
        Long maxId = events.isEmpty() ? 0L : events.get(0).getId();
        NotificationSeenMarker marker = notificationSeenRepo.findById(1L).orElse(new NotificationSeenMarker());
        marker.setId(1L);
        marker.setLastSeenId(maxId);
        notificationSeenRepo.save(marker);

        return "notifications";
    }
    @GetMapping("/api/qa/notifications/unread-count")
    @ResponseBody
    public Map<String, Long> getUnreadNotificationCount(HttpSession session) {
        Map<String, Long> result = new HashMap<>();
        if (session.getAttribute("role") == null) {
            result.put("unread", 0L);
            return result;
        }
        NotificationSeenMarker marker = notificationSeenRepo.findById(1L).orElse(new NotificationSeenMarker());
        long unread = notificationRepo.countByIdGreaterThan(marker.getLastSeenId());
        result.put("unread", unread);
        return result;
    }

    @GetMapping("/api/qa/grade-stock")
    @ResponseBody
    public ResponseEntity<Map<String, Double>> getGradeStock(HttpSession session) {
        if (session.getAttribute("username") == null) {
            return ResponseEntity.status(401).build();
        }
        Map<String, Double> stockMap = new HashMap<>();
        List<ProductionBatch> approvedBatches = productionRepo.findAll().stream()
                .filter(b -> "APPROVED".equals(b.getStatus()))
                .collect(Collectors.toList());
        List<BlendBalance> remnants = blendBalanceRepo.findAll();
        List<GradeTransaction> transactions = txRepo.findAll();
        List<StockProduction> stockProductions = stockProductionRepo.findAll();
        Set<String> stockLotNumbers = stockProductions.stream()
                .filter(sp -> !"REJECTED".equals(sp.getStatus()))
                .map(StockProduction::getLotNumber)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        for (String grade : ALL_GRADES) {
            double fresh = computeFreshStockForGrade(
                    grade, approvedBatches, stockProductions, transactions, stockLotNumbers);
            double remnant = computeRemnantStockForGrade(grade, remnants);
            stockMap.put(grade, round(Math.max(0.0, fresh + remnant)));
        }
        return ResponseEntity.ok(stockMap);
    }

    private double computeFreshStockForGrade(String grade,
                                             List<ProductionBatch> approvedBatches,
                                             List<StockProduction> stockProductions,
                                             List<GradeTransaction> transactions,
                                             Set<String> stockLotNumbers) {
        Map<String, Double> rawByLot = new LinkedHashMap<>();

        boolean isGtGrade = grade != null && grade.toUpperCase().startsWith("GT ");

        for (ProductionBatch batch : approvedBatches) {
            if (batch.getLotNumber() == null) continue;
            boolean batchIsGt = BatchIdUtils.isGreenTea(batch.getLotNumber()) || BatchIdUtils.isGreenTea(batch.getProductionId());
            if (isGtGrade != batchIsGt) continue;
            Double val = getRawProdValue(batch, grade);
            if (val != null && val > 0) {
                rawByLot.merge(batch.getLotNumber(), val, Double::sum);
            }
        }

        for (StockProduction sp : stockProductions) {
            if ("REJECTED".equals(sp.getStatus()) || sp.getLotNumber() == null) continue;
            boolean spIsGt = BatchIdUtils.isGreenTea(sp.getLotNumber());
            if (isGtGrade != spIsGt) continue;
            Double spValNullable = getRawStockProdValue(sp, grade);
            double originalQty = (spValNullable != null) ? spValNullable : 0.0;

            for (GradeTransaction tx : transactions) {
                if (!sp.getLotNumber().equals(tx.getSourceLotNumber())) continue;
                if (tx.getSourceGrade() != null && (grade.equalsIgnoreCase(tx.getSourceGrade()) ||
                        ("REFUSE".equals(grade) && "REFUSEDTEA".equalsIgnoreCase(tx.getSourceGrade())))) {
                    originalQty -= (tx.getSourceQty() != null ? tx.getSourceQty() : 0.0);
                }
                Double txVal = getRawTxValue(tx, grade);
                originalQty += (txVal != null) ? txVal : 0.0;
            }
            if (originalQty != 0.0) {
                rawByLot.merge(sp.getLotNumber(), originalQty, Double::sum);
            }
        }

        double lotStockSum = 0.0;
        for (Map.Entry<String, Double> entry : rawByLot.entrySet()) {
            double usedQty = Optional.ofNullable(blendingRepo.sumUndeductedApprovedQuantityByBatchAndGrade(entry.getKey(), grade)).orElse(0.0);
            if ("REFUSE".equals(grade)) {
                usedQty += Optional.ofNullable(blendingRepo.sumUndeductedApprovedQuantityByBatchAndGrade(entry.getKey(), "REFUSEDTEA")).orElse(0.0);
            }
            double remaining = entry.getValue() - usedQty;
            if (remaining > 0) {
                lotStockSum += remaining;
            }
        }

        double txAdded = 0.0;
        double txSubtracted = 0.0;
        for (GradeTransaction tx : transactions) {
            if (tx.getSourceLotNumber() != null && stockLotNumbers.contains(tx.getSourceLotNumber())) {
                continue;
            }
            if (tx.getSourceGrade() != null && (grade.equalsIgnoreCase(tx.getSourceGrade()) ||
                    ("REFUSE".equals(grade) && "REFUSEDTEA".equalsIgnoreCase(tx.getSourceGrade())))) {
                txSubtracted += tx.getSourceQty() != null ? tx.getSourceQty() : 0.0;
            }
            Double txValueNullable = getRawTxValue(tx, grade);
            txAdded += (txValueNullable != null) ? txValueNullable : 0.0;
        }

        return Math.max(0.0, lotStockSum + txAdded - txSubtracted);
    }

    private double computeRemnantStockForGrade(String grade, List<BlendBalance> remnants) {
        double remnantStock = 0.0;
        for (BlendBalance rem : remnants) {
            Double originalQtyNullable = getRawBalanceValue(rem, grade);
            double originalQty = (originalQtyNullable != null) ? originalQtyNullable : 0.0;

            double usedQty = Optional.ofNullable(blendingRepo.sumQuantityByBatchAndGrade(rem.getBlendId(), grade)).orElse(0.0);
            if ("REFUSE".equals(grade)) {
                usedQty += Optional.ofNullable(blendingRepo.sumQuantityByBatchAndGrade(rem.getBlendId(), "REFUSEDTEA")).orElse(0.0);
            }
            double remaining = originalQty - usedQty;
            if (remaining > 0) {
                remnantStock += remaining;
            }
        }
        return remnantStock;
    }

    // Helper that returns the raw (nullable) value from a ProductionBatch for presence checks.
    private Double getRawProdValue(ProductionBatch batch, String grade) {
        if (batch == null || grade == null) return null;
        return switch (grade.toUpperCase()) {
            case "OP1" -> batch.getOp1();
            case "OPA" -> batch.getOpa();
            case "BOP1" -> batch.getBop1();
            case "PEKOE" -> batch.getPekoe();
            case "BOP" -> batch.getBop();
            case "BOPF" -> batch.getBopf();
            case "EB" -> batch.getEb();
            case "FFSP" -> batch.getFfsp();
            case "FFEXS" -> batch.getFfexs();
            case "BOP1A" -> batch.getBop1A();
            case "DUST" -> batch.getDust();
            case "BM" -> batch.getBm();
            case "BP" -> batch.getBp();
            case "REFUSE", "REFUSEDTEA" -> batch.getRefusedTea();
            case "GT BOPF" -> batch.getBopf();
            case "GT OP" -> batch.getOp();
            case "GT OPA" -> batch.getOpa();
            default -> null;
        };
    }
    private void resyncWitheringIntake(String batchId) {
        if (batchId == null || batchId.isBlank()) return;
        String target = batchId.trim();
        List<WitheringPoint> rows = witheringRepo.findAll().stream()
                .filter(w -> w.getBatchId() != null && w.getBatchId().trim().equals(target))
                .collect(Collectors.toList());
        if (rows.isEmpty()) return;
        double intake = round(waitingRepo.findByBatchId(target).stream()
                .mapToDouble(r -> r.getWeight() != null ? r.getWeight() : 0.0).sum());
        for (WitheringPoint w : rows) {
            w.setIntakeWeight(intake);
            w.setIntakeAdjustedAt(LocalDateTime.now());
            w.setIntakeAdjustedBy("QA weighing edit");
            witheringRepo.save(w);
        }
    }

    private Double getRawBalanceValue(BlendBalance balance, String grade) {
        if (balance == null || grade == null) return null;
        return switch (grade.toUpperCase()) {
            case "OP1" -> balance.getOp1();
            case "OPA" -> balance.getOpa();
            case "BOP1" -> balance.getBop1();
            case "PEKOE" -> balance.getPekoe();
            case "BOP" -> balance.getBop();
            case "BOPF" -> balance.getBopf();
            case "EB" -> balance.getEb();
            case "FFSP" -> balance.getFfsp();
            case "FFEXS" -> balance.getFfexs();
            case "BOP1A" -> balance.getBop1A();
            case "DUST" -> balance.getDust();
            case "BM" -> balance.getBm();
            case "BP" -> balance.getBp();
            case "REFUSE", "REFUSEDTEA" -> balance.getRefusedTea();
            case "GT BOPF" -> balance.getGtBopf();
            case "GT OP" -> balance.getGtOp();
            case "GT OPA" -> balance.getGtOpa();
            default -> null;
        };
    }

    private Double getRawTxValue(GradeTransaction tx, String grade) {
        if (tx == null || grade == null) return null;
        return switch (grade.toUpperCase()) {
            case "OP1"    -> tx.getOp1();
            case "OPA"    -> tx.getOpa();
            case "BOP1"   -> tx.getBop1();
            case "PEKOE"  -> tx.getPekoe();
            case "BOP"    -> tx.getBop();
            case "BOPF"   -> tx.getBopf();
            case "EB"     -> tx.getEb();
            case "FFSP"   -> tx.getFfsp();
            case "FFEXS"  -> tx.getFfexs();
            case "BOP1A"  -> tx.getBop1A();
            case "DUST"   -> tx.getDust();
            case "BM"     -> tx.getBm();
            case "BP"     -> tx.getBp();
            case "REFUSE", "REFUSEDTEA" -> tx.getRefusedTea();
            case "GT BOPF" -> tx.getGtBopf();
            case "GT OP" -> tx.getGtOp();
            case "GT OPA" -> tx.getGtOpa();
            default -> null;
        };
    }

    private Double getRawStockProdValue(StockProduction sp, String grade) {
        if (sp == null || grade == null) return null;
        return switch (grade.toUpperCase()) {
            case "OP1"    -> sp.getOp1();
            case "OPA"    -> sp.getOpa();
            case "BOP1"   -> sp.getBop1();
            case "PEKOE"  -> sp.getPekoe();
            case "BOP"    -> sp.getBop();
            case "BOPF"   -> sp.getBopf();
            case "EB"     -> sp.getEb();
            case "FFSP"   -> sp.getFfsp();
            case "FFEXS"  -> sp.getFfexs();
            case "BOP1A"  -> sp.getBop1A();
            case "DUST"   -> sp.getDust();
            case "BM"     -> sp.getBm();
            case "BP"     -> sp.getBp();
            case "REFUSE", "REFUSEDTEA" -> sp.getRefusedTea();
            case "GT BOPF" -> sp.getBopf();
            case "GT OP" -> sp.getOp();
            case "GT OPA" -> sp.getOpa();
            default -> null;
        };
    }

    private double getGradeValueFromTx(GradeTransaction tx, String grade) {
        Double v = getRawTxValue(tx, grade);
        return (v != null) ? v : 0.0;
    }

    private double extractProdStock(ProductionBatch batch, String grade) {
        Double v = getRawProdValue(batch, grade);
        return (v != null) ? v : 0.0;
    }

    private double extractRemnantStock(BlendBalance balance, String grade) {
        Double v = getRawBalanceValue(balance, grade);
        return (v != null) ? v : 0.0;
    }
    @GetMapping("/api/qa/stock-lots")
    @ResponseBody
    public ResponseEntity<Map<String, Double>> getStockLotsForGradeApi(@RequestParam String grade, HttpSession session) {
        if (session.getAttribute("username") == null) {
            return ResponseEntity.status(401).build();
        }
        return ResponseEntity.ok(getStockLotsForGrade(grade));
    }

    private Map<String, Double> getStockLotsForGrade(String grade) {
        Map<String, Double> lotMap = new HashMap<>();
        List<GradeTransaction> transactions = txRepo.findAll();
        String normalizedGrade = "REFUSEDTEA".equalsIgnoreCase(grade) ? "REFUSE" : grade.toUpperCase();

        boolean isGtGrade = normalizedGrade.startsWith("GT ");
        for (StockProduction sp : stockProductionRepo.findAll()) {
            if ("REJECTED".equals(sp.getStatus())) continue;
            if (sp.getLotNumber() == null) continue;
            if (isGtGrade != BatchIdUtils.isGreenTea(sp.getLotNumber())) continue;

            Double rawVal = getRawStockProdValue(sp, normalizedGrade);
            double amount = (rawVal != null) ? rawVal : 0.0;

            for (GradeTransaction tx : transactions) {
                if (sp.getLotNumber().equals(tx.getSourceLotNumber())) {
                    // Subtract what was moved OUT of this lot as the source grade
                    if (tx.getSourceGrade() != null &&
                            (normalizedGrade.equalsIgnoreCase(tx.getSourceGrade()) ||
                                    (normalizedGrade.equals("REFUSE") && "REFUSEDTEA".equalsIgnoreCase(tx.getSourceGrade())))) {
                        amount -= (tx.getSourceQty() != null ? tx.getSourceQty() : 0.0);
                    }
                    // Add back whatever landed in this lot as a target grade
                    Double targetVal = getRawTxValue(tx, normalizedGrade);
                    amount += (targetVal != null) ? targetVal : 0.0;
                }
            }

            double usedByBlending = Optional.ofNullable(blendingRepo.sumUndeductedApprovedQuantityByBatchAndGrade(sp.getLotNumber(), normalizedGrade)).orElse(0.0);
            if ("REFUSE".equals(normalizedGrade)) {
                usedByBlending += Optional.ofNullable(blendingRepo.sumUndeductedApprovedQuantityByBatchAndGrade(sp.getLotNumber(), "REFUSEDTEA")).orElse(0.0);
            }
            amount = round(amount - usedByBlending);
            if (amount > 0) {
                lotMap.put(sp.getLotNumber(), amount);
            }
        }
        return lotMap;
    }

    // --------------------------------------------------
    // 2. DRYING RECORDS QA CONTROLS
    // --------------------------------------------------
    @GetMapping("/qa-drying-records")
    public String viewDryingRecords(
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            HttpSession session, Model model){

        if(!"QA".equals(session.getAttribute("role"))) return "redirect:/login";

        // ✅ FIX #5: Show PENDING, DRYING, APPROVED, and CONSOLIDATED batches in QA drying tab
        // APPROVED batches show with a badge for reference but cannot be re-approved
        List<ProductionBatch> dryingRecords = productionRepo.findAll().stream()
                .filter(b -> "DRYING".equals(b.getStatus()) || "PENDING".equals(b.getStatus()) || "APPROVED".equals(b.getStatus()) || "CONSOLIDATED".equals(b.getStatus()))
                .collect(Collectors.toList());

        // ✅ FIX: Apply Date Range Filter by dryingDate (with fallback to productionDate)
        // This allows drying data from different dates to show up in QA
        LocalDate start = parseDateOrNull(startDate);
        LocalDate end = parseDateOrNull(endDate);
        if (start != null) {
            dryingRecords = dryingRecords.stream()
                    .filter(r -> {
                        LocalDate dateToCheck = r.getDryingDate() != null ? r.getDryingDate() : r.getProductionDate();
                        return dateToCheck != null && !dateToCheck.isBefore(start);
                    })
                    .collect(Collectors.toList());
        }
        if (end != null) {
            dryingRecords = dryingRecords.stream()
                    .filter(r -> {
                        LocalDate dateToCheck = r.getDryingDate() != null ? r.getDryingDate() : r.getProductionDate();
                        return dateToCheck != null && !dateToCheck.isAfter(end);
                    })
                    .collect(Collectors.toList());
        }

        Collections.reverse(dryingRecords); // Most recent first

        model.addAttribute("dryingRecords", dryingRecords);
        model.addAttribute("startDate", startDate);
        model.addAttribute("endDate", endDate);
        System.out.println("DEBUG: Found " + dryingRecords.size() + " drying records");
        for (ProductionBatch b : dryingRecords) {
            System.out.println("  - " + b.getLotNumber() + " | Status: " + b.getStatus() + " | DryingDate: " + b.getDryingDate());
        }
        return "qa_drying_records";
    }


    // Asynchronous API endpoint for QA Updates with server-side validation
    @PostMapping("/api/qa/drying/update-status")
    @ResponseBody
    public ResponseEntity<?> updateDryingStatusAjax(
            @RequestParam Long id,
            @RequestParam String status,
            @RequestParam(required = false) Double humidity,
            HttpSession session) {

        String username = (String) session.getAttribute("username");
        if (username == null || !"QA".equals(session.getAttribute("role"))) {
            return ResponseEntity.status(401).body(Map.of("error", "Unauthorized access."));
        }

        try {
            ProductionBatch batch = productionRepo.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("Batch ID not found: " + id));
            if ("APPROVED".equalsIgnoreCase(status) && !"DRYING".equals(batch.getStatus())) {
                return ResponseEntity.badRequest().body(Map.of("error", "Drying data must be submitted before approval."));
            }
            if ("APPROVED".equalsIgnoreCase(status)) {
                if (humidity == null || humidity <= 0) {
                    return ResponseEntity.badRequest().body(Map.of("error", "Validation Failed: Valid environmental humidity required for approval."));
                }
                batch.setHumidity(humidity);
            }

            batch.setStatus(status.toUpperCase());
            batch.setProcessedByQA(true);
            // FIX (Issue 4): dryingOfficer must stay as the officer who actually ran
            // Rolling/Drying (set by RollingController). QA approving/consolidating
            // a batch is a separate action and must never overwrite that value with
            // whichever QA user happens to be logged in.

// ✅ FIX #3: When approved, ensure timestamp is set for production workflow

// ✅ FIX #3: When approved, ensure timestamp is set for production workflow
            if ("APPROVED".equalsIgnoreCase(status)) {
                batch.setProcessedByQA(true);
                logger.info("Batch {} approved by QA officer {}. Ready for production workflow.", batch.getLotNumber(), username);
            }

            productionRepo.save(batch);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "message", "QA Status synced successfully.",
                    "newStatus", batch.getStatus()
            ));
        } catch (Exception e) {
            logger.error("Error approving drying batch id={}: {}", id, e.getMessage(), e);
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    // approve helper retained (keeps original behavior)
    private String approveDryingInternal(Long id, Double humidity, String username) {
        ProductionBatch batch = productionRepo.findById(id).orElseThrow();
        logger.info("Approving drying batch id={} before: temp={}, moisture={}, status={}",
                id, batch.getTemperature(), batch.getMoistureContent(), batch.getStatus());
        batch.setHumidity(humidity != null ? humidity : batch.getHumidity() != null ? batch.getHumidity() : 0.0);
        batch.setStatus("APPROVED");
        batch.setProcessedByQA(true);
        // FIX (Issue 4): dryingOfficer must stay as the officer who actually ran
        // Rolling/Drying (set by RollingController). QA approving a batch here is a
        // separate action and must never overwrite that value.

        // Keep grade distribution performed here if you want auto calculation on POST approve
        // calculateAndDistributeGrades(batch);
        productionRepo.save(batch);

        logger.info("Approved drying batch id={} after: humidity={}, status={}, dryingOfficer={}",
                id, batch.getHumidity(), batch.getStatus(), batch.getDryingOfficer());
        return "redirect:/qa-drying-records?success";
    }

    @PostMapping("/qa/drying/approve")
    public String approveDrying(@RequestParam Long id,
                                @RequestParam(required = false) Double humidity,
                                HttpSession session) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        String username = (String) session.getAttribute("username");
        return approveDryingInternal(id, humidity, username);
    }

    @GetMapping("/qa/drying/approve")
    public String approveDryingGet(@RequestParam Long id,
                                   @RequestParam(required = false) Double humidity,
                                   HttpSession session) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        logger.warn("Fallback GET /qa/drying/approve invoked for id={} (temporary)", id);
        String username = (String) session.getAttribute("username");
        return approveDryingInternal(id, humidity, username);
    }

    // --------------------------------------------------
    // 3. WAITING, ROLLING, WITHERING, MASS PRODUCTION, ETC.
    // These methods preserved as original. (Kept unchanged.)
    // --------------------------------------------------
    @GetMapping("/waiting")
    public String viewWaitingRecords(HttpSession session, Model model) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";

        List<WaitingPoint> records = waitingRepo.findAll().stream()
                .sorted(Comparator.comparing(WaitingPoint::getId).reversed())
                .collect(Collectors.toList());

        for (WaitingPoint record : records) {
            if (record.getSupplierName() == null || record.getSupplierName().isEmpty()) {
                supplierRepo.findBySupplierId(record.getSupplierId())
                        .ifPresent(s -> record.setSupplierName(s.getName()));
            }
        }

        Map<String, Double> batchTotals = records.stream()
                .filter(r -> r.getBatchId() != null && !r.getBatchId().isBlank())
                .collect(Collectors.groupingBy(
                        WaitingPoint::getBatchId,
                        Collectors.summingDouble(r -> r.getWeight() != null ? r.getWeight() : 0.0)
                ));

        List<WaitingRecordRow> rows = records.stream()
                .map(r -> {
                    if (r.getBatchId() == null || r.getBatchId().isBlank()) {
                        return new WaitingRecordRow(r, null);
                    }
                    double total = batchTotals.getOrDefault(r.getBatchId(), 0.0);
                    double weight = r.getWeight() != null ? r.getWeight() : 0.0;
                    double percent = total > 0 ? Math.round((weight / total) * 10000.0) / 100.0 : 0.0;
                    return new WaitingRecordRow(r, percent);
                })
                .collect(Collectors.toList());

        // REPLACE WITH:
        model.addAttribute("records", rows);

        List<String> finalizedBatchIds = waitingRepo.findByStatusOrderByDateDesc("FINALIZED").stream()
                .map(WaitingPoint::getBatchId)
                .filter(b -> b != null && !b.isBlank())
                .distinct()
                .sorted()
                .collect(Collectors.toList());
        model.addAttribute("finalizedBatchIds", finalizedBatchIds);

        return "waiting_records_view";
    }


    @PostMapping("/waiting/delete/{id}")
    public String deleteWaitingRecord(@PathVariable Long id, HttpSession session, RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        Admin admin = adminRepo.findByUsername(session.getAttribute("username").toString());
        if (admin == null || !permissionService.hasPermission(admin, "QA_DELETE_WEIGHING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to delete weighing records.");
            return "redirect:/waiting";
        }
        WaitingPoint rec = waitingRepo.findById(id).orElse(null);
        if (rec == null) {
            ra.addFlashAttribute("error", "Record not found.");
            return "redirect:/waiting";
        }
        String batchId = rec.getBatchId();
        waitingRepo.deleteById(id);
        resyncWitheringIntake(batchId);
        return "redirect:/waiting?deleted=true";
    }

    @GetMapping("/waiting/edit/{id}")
    public String editWaitingRecordForm(@PathVariable Long id, HttpSession session, Model model) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        WaitingPoint record = waitingRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Waiting record not found: " + id));
        model.addAttribute("record", record);
        return "edit_waiting_record";
    }

    @PostMapping("/waiting/update")
    @Transactional
    public String updateWaitingRecord(@ModelAttribute("record") WaitingPoint submitted,
                                      @RequestParam(value = "renameWholeBatch", required = false, defaultValue = "false") boolean renameWholeBatch,
                                      HttpSession session,
                                      RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        if (submitted.getId() == null) {
            ra.addFlashAttribute("error", "Record id missing. Please reopen the record and try again.");
            return "redirect:/waiting";
        }
        Admin admin = adminRepo.findByUsername(session.getAttribute("username").toString());
        if (admin == null || !permissionService.hasPermission(admin, "QA_EDIT_WEIGHING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to edit weighing records.");
            return "redirect:/waiting";
        }

        WaitingPoint existing = waitingRepo.findById(submitted.getId())
                .orElseThrow(() -> new IllegalArgumentException("Waiting record not found: " + submitted.getId()));

        if (submitted.getWeight() == null || submitted.getWeight() <= 0) {
            ra.addFlashAttribute("error", "Weight must be a positive number.");
            return "redirect:/waiting/edit/" + submitted.getId();
        }

        String oldBatchId = existing.getBatchId() != null ? existing.getBatchId().trim() : "";
        String newBatchId = submitted.getBatchId() != null ? submitted.getBatchId().trim() : "";
        if (!oldBatchId.isEmpty() && newBatchId.isEmpty()) {
            ra.addFlashAttribute("error", "Batch ID cannot be empty for a finalized record.");
            return "redirect:/waiting/edit/" + submitted.getId();
        }
        if (newBatchId.contains("+")) {
            ra.addFlashAttribute("error", "Weighing Batch ID cannot contain '+'.");
            return "redirect:/waiting/edit/" + submitted.getId();
        }

        boolean batchChanged = !newBatchId.equals(oldBatchId);
        double oldWeight = existing.getWeight() != null ? existing.getWeight() : 0.0;
        existing.setWeight(submitted.getWeight());

        if (batchChanged && renameWholeBatch && !oldBatchId.isEmpty()) {
            boolean oldHasDownstream = !witheringRepo.findAll().stream()
                    .filter(w -> w.getBatchId() != null && w.getBatchId().trim().equals(oldBatchId))
                    .toList().isEmpty() || findRollingContaining(oldBatchId) != null;
            boolean newHasDownstream = !witheringRepo.findAll().stream()
                    .filter(w -> w.getBatchId() != null && w.getBatchId().trim().equals(newBatchId))
                    .toList().isEmpty() || findRollingContaining(newBatchId) != null;
            if (oldHasDownstream && newHasDownstream) {
                ra.addFlashAttribute("error", "Cannot rename to '" + newBatchId + "' because Withering/Rolling records already exist for that Batch ID.");
                return "redirect:/waiting/edit/" + submitted.getId();
            }

            waitingRepo.save(existing);
            syncBatchIdAcrossChain(oldBatchId, newBatchId);
            resyncWitheringIntake(newBatchId);
        } else {
            if (batchChanged) {
                existing.setBatchId(newBatchId);
            }
            waitingRepo.save(existing);
            if (!oldBatchId.isEmpty()) {
                resyncWitheringIntake(oldBatchId);
            }
            if (!newBatchId.isEmpty() && !newBatchId.equals(oldBatchId)) {
                resyncWitheringIntake(newBatchId);
            }
        }

        StringBuilder msg = new StringBuilder();
        if (Math.abs(oldWeight - submitted.getWeight()) > 0.0001) {
            msg.append("Weight corrected for ").append(existing.getSupplierName())
                    .append(" (batch ").append(newBatchId.isEmpty() ? oldBatchId : newBatchId).append("): ")
                    .append(oldWeight).append("kg -> ").append(submitted.getWeight()).append("kg");
        }
        if (batchChanged) {
            if (msg.length() > 0) msg.append("; ");
            msg.append("Batch ID updated").append(renameWholeBatch ? " (whole batch)" : " (single row)")
                    .append(": '").append(oldBatchId).append("' -> '").append(newBatchId).append("'");
        }
        if (msg.length() > 0) {
            NotificationEvent event = new NotificationEvent();
            event.setEventType("WEIGHING_CORRECTION");
            event.setMessage(msg + " by " + session.getAttribute("username"));
            notificationRepo.save(event);
        }

        ra.addFlashAttribute("successMessage", "Record updated successfully.");
        return "redirect:/waiting";
    }
    @GetMapping("/waiting/add-to-batch")
    public String addToBatchForm(HttpSession session, Model model) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";

        List<String> finalizedBatchIds = waitingRepo.findByStatusOrderByDateDesc("FINALIZED").stream()
                .map(WaitingPoint::getBatchId)
                .filter(b -> b != null && !b.isBlank())
                .distinct()
                .sorted()
                .collect(Collectors.toList());

        model.addAttribute("finalizedBatchIds", finalizedBatchIds);
        return "add_to_existing_batch";
    }

    @PostMapping("/waiting/add-to-batch")
    public String addToBatchSave(@RequestParam("batchId") String batchId,
                                 @RequestParam("supplierId") String supplierId,
                                 @RequestParam("weight") Double weight,
                                 @RequestParam(value = "grossWeight", required = false) Double grossWeight,
                                 @RequestParam(value = "bags", required = false) Integer bags,
                                 HttpSession session,
                                 RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        Admin admin = adminRepo.findByUsername(session.getAttribute("username").toString());
        if (admin == null || !permissionService.hasPermission(admin, "QA_BACKFILL_WEIGHING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to add missed records to a batch.");
            return "redirect:/waiting";
        }

        if (batchId == null || batchId.isBlank()) {
            ra.addFlashAttribute("error", "Please select an existing batch.");
            return "redirect:/waiting";
        }
        if (supplierId == null || supplierId.isBlank()) {
            ra.addFlashAttribute("error", "Supplier ID is required.");
            return "redirect:/waiting";
        }
        if (weight == null || weight <= 0) {
            ra.addFlashAttribute("error", "Weight must be a positive number.");
            return "redirect:/waiting";
        }

        // Copy date/section/lotNumber/route from an existing record in this exact
        // batch — this is what eliminates the typo risk entirely: the officer picks
        // the batch from a dropdown, never retypes the batchId string by hand.
        List<WaitingPoint> siblingRecords = waitingRepo.findByBatchId(batchId.trim());
        if (siblingRecords == null || siblingRecords.isEmpty()) {
            ra.addFlashAttribute("error", "Selected batch has no existing records.");
            return "redirect:/waiting";
        }
        WaitingPoint template = siblingRecords.get(0);

        WaitingPoint wp = new WaitingPoint();
        wp.setBatchId(template.getBatchId());
        wp.setDate(template.getDate());
        wp.setSection(template.getSection());
        wp.setLotNumber(template.getLotNumber());
        wp.setRoute(template.getRoute());

        wp.setSupplierId(supplierId.trim());
        supplierRepo.findBySupplierId(supplierId.trim())
                .ifPresentOrElse(s -> wp.setSupplierName(s.getName()), () -> wp.setSupplierName(""));

        wp.setWeight(weight);
        wp.setGrossWeight(grossWeight);
        wp.setBags(bags);

        wp.setOfficerName("BACKFILL:" + session.getAttribute("username"));
        wp.setStatus("FINALIZED");
        wp.setFinalizedAt(LocalDateTime.now());

        waitingRepo.save(wp);
        resyncWitheringIntake(wp.getBatchId());

        NotificationEvent event = new NotificationEvent();
        event.setEventType("WEIGHING_BACKFILL");
        event.setMessage(session.getAttribute("username") + " added a missed record for supplier "
                + wp.getSupplierId() + " to finalized batch " + wp.getBatchId() + " (" + weight + "kg)");
        notificationRepo.save(event);

        ra.addFlashAttribute("successMessage", "Missing record added to batch " + wp.getBatchId() + ".");
        return "redirect:/waiting";
    }

    @GetMapping("/qa-rolling-records")
    public String viewRollingRecords(HttpSession session, Model model){
        if(!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        List<RollingPoint> allRecords = rollingRepo.findAll();
        Map<String, RollingPoint> groupedMap = new LinkedHashMap<>();
        for(RollingPoint r : allRecords){
            String bid = r.getBatchId();
            if(bid == null) continue;

            double weightIn = r.getWeightIn() != null ? r.getWeightIn() : 0;
            double d1 = r.getDhool1() != null ? r.getDhool1() : 0;
            double d2 = r.getDhool2() != null ? r.getDhool2() : 0;
            double d3 = r.getDhool3() != null ? r.getDhool3() : 0;
            double bulk = r.getBigBulk() != null ? r.getBigBulk() : 0;
            if(groupedMap.containsKey(bid)){
                RollingPoint e = groupedMap.get(bid);
                double newWeight = (e.getWeightIn() != null ? e.getWeightIn() : 0) + weightIn;
                double nd1 = (e.getDhool1() != null ? e.getDhool1() : 0) + d1;
                double nd2 = (e.getDhool2() != null ? e.getDhool2() : 0) + d2;
                double nd3 = (e.getDhool3() != null ? e.getDhool3() : 0) + d3;
                double nb = (e.getBigBulk() != null ? e.getBigBulk() : 0) + bulk;

                e.setWeightIn(round(newWeight));
                e.setDhool1(round(nd1));
                e.setDhool2(round(nd2));
                e.setDhool3(round(nd3));
                e.setBigBulk(round(nb));
                double totalOut = nd1 + nd2 + nd3 + nb;
                e.setProcessLoss(round(newWeight - totalOut));
                // ✅ FIX #1: Preserve rainfall and weather condition when updating existing batch
                e.setRainfall(r.getRainfall());
                e.setWeatherCondition(r.getWeatherCondition());
            } else {
                RollingPoint display = new RollingPoint();
                display.setBatchId(bid);

                display.setEntryDate(r.getEntryDate());
                display.setRollingDate(r.getRollingDate() != null ? r.getRollingDate() : r.getEntryDate());
                display.setWeightIn(weightIn);
                display.setDhool1(d1);
                display.setDhool2(d2);
                display.setDhool3(d3);
                display.setBigBulk(bulk);
                display.setProcessLoss(r.getProcessLoss() != null ? r.getProcessLoss() : 0);
                String actualName = (r.getOfficerName() != null && !r.getOfficerName().isBlank()) ?
                        r.getOfficerName() :
                        (r.getRollingOfficer() != null ? r.getRollingOfficer() : "Unknown Officer");
                display.setOfficerName(actualName);
                display.setRollingOfficer(actualName);
                // ✅ FIX #1: Include rainfall and weather condition in display
                display.setRainfall(r.getRainfall());
                display.setWeatherCondition(r.getWeatherCondition());

                groupedMap.put(bid, display);
            }
        }

        List<RollingPoint> finalHistory = new ArrayList<>(groupedMap.values());
        finalHistory.sort(Comparator
                .comparing(RollingPoint::getRollingDate, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(RollingPoint::getEntryDate, Comparator.nullsLast(Comparator.reverseOrder())));

        double totalInput = 0.0;
        double totalOutput = 0.0;
        double totalLoss = 0.0;
        for (RollingPoint r : finalHistory) {
            double weightIn = r.getWeightIn() != null ?
                    r.getWeightIn() : 0;
            double d1 = r.getDhool1() != null ? r.getDhool1() : 0;
            double d2 = r.getDhool2() != null ?
                    r.getDhool2() : 0;
            double d3 = r.getDhool3() != null ? r.getDhool3() : 0;
            double bulk = r.getBigBulk() != null ?
                    r.getBigBulk() : 0;

            double output = d1 + d2 + d3 + bulk;
            double loss = weightIn - output;
            totalInput += weightIn;
            totalOutput += output;
            totalLoss += loss;
        }

        double avgLoss = !finalHistory.isEmpty() ?
                totalLoss / finalHistory.size() : 0;

        model.addAttribute("totalInput", round(totalInput));
        model.addAttribute("totalOutput", round(totalOutput));
        model.addAttribute("avgLoss", round(avgLoss));
        model.addAttribute("rollingRecords", finalHistory);
        return "qa_rolling_records";
    }

    @GetMapping("/qa-withering-records")
    public String viewWitheringRecords(HttpSession session, Model model) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        List<WitheringPoint> allRecords = witheringRepo.findAll();
        Map<String, WitheringPoint> map = new LinkedHashMap<>();
        for (WitheringPoint r : allRecords) {
            String bid = r.getBatchId();
            if (bid == null) continue;

            double before = r.getIntakeWeight() != null ? r.getIntakeWeight() : 0;
            double after = r.getWitheredWeight() != null ? r.getWitheredWeight() : 0;
            if (map.containsKey(bid)) {
                WitheringPoint existing = map.get(bid);
                existing.setIntakeWeight((existing.getIntakeWeight() != null ? existing.getIntakeWeight() : 0) + before);
                existing.setWitheredWeight((existing.getWitheredWeight() != null ? existing.getWitheredWeight() : 0) + after);
                if ((existing.getEndTime() == null || "--:--".equals(existing.getEndTime())) && r.getEndTime() != null) {
                    existing.setEndTime(r.getEndTime());
                }
            } else {
                WitheringPoint d = new WitheringPoint();
                d.setBatchId(bid);
                d.setIntakeWeight(before);
                d.setWitheredWeight(after);
                d.setDate(r.getDate());

                d.setOfficerName(r.getOfficerName() != null ? r.getOfficerName() : "Unknown");
                d.setLabors(r.getLabors() != null ? r.getLabors() : "Not Assigned");
                d.setTimeTaken(r.getTimeTaken() != null ? r.getTimeTaken() : "0h 00m");

                d.setStartTime(r.getStartTime() != null ? r.getStartTime() : "--:--");
                d.setEndTime(r.getEndTime() != null ? r.getEndTime() : "--:--");

                map.put(bid, d);
            }
        }

        List<WitheringPoint> list = new ArrayList<>(map.values());
        list.sort(Comparator.comparing(WitheringPoint::getDate, Comparator.nullsLast(Comparator.reverseOrder())));

        model.addAttribute("witheringRecords", list);
        return "qa_withering_records";
    }

    @GetMapping("/mass-production")
    public String viewMassProduction(@RequestParam(required=false) String startDate, @RequestParam(required=false) String endDate, HttpSession session, Model model){
        if(!"QA".equals(session.getAttribute("role"))) return "redirect:/login";

        // ✅ FIXED: Changed variable type from List<Object[]> to List<MassProductionDTO>
        List<MassProductionDTO> raw = waitingRepo.aggregateWeightByDate();
        List<MassProductionDTO> list = new ArrayList<>();

        LocalDate parsedStart = parseDateOrNull(startDate);
        LocalDate parsedEnd = parseDateOrNull(endDate);
        LocalDate start = parsedStart != null ? parsedStart : LocalDate.of(1970, 1, 1);
        LocalDate end = parsedEnd != null ? parsedEnd : LocalDate.of(2099, 12, 31);

        // ✅ FIXED: Updated iterator and reading syntax to use DTO getter methods instead of index casting
        for(MassProductionDTO r : raw){
            if(r.getDate() == null) continue;
            LocalDate d = r.getDate();
            if(!d.isBefore(start) && !d.isAfter(end)){
                double weight = r.getTotalWeight();
                // ✅ FIX #2: Fetch estimatedAmount from database
                MassProduction mp = massProductionRepo.findByDate(d).orElse(null);
                double actual = mp != null && mp.getActualMadeTea() != null ? mp.getActualMadeTea() : 0.0;
                double estimated = mp != null && mp.getEstimatedAmount() != null ? mp.getEstimatedAmount() : 0.0;

                MassProductionDTO dto = new MassProductionDTO(d, weight, actual);
                // ✅ FIX #2: Set the custom estimated amount
                dto.setEstimatedAmount(estimated);
                list.add(dto);
            }
        }
        model.addAttribute("productionList", list);

        // ✅ To-date summary cards (Net Received & Actual Made, cumulative up to today)
        LocalDate today = LocalDate.now();

        double toDateNetReceived = raw.stream()
                .filter(r -> r.getDate() != null && !r.getDate().isAfter(today))
                .mapToDouble(MassProductionDTO::getTotalWeight)
                .sum();

        double toDateActualMade = massProductionRepo.findAll().stream()
                .filter(r -> r.getDate() != null && !r.getDate().isAfter(today))
                .mapToDouble(r -> r.getActualMadeTea() != null ? r.getActualMadeTea() : 0.0)
                .sum();

        LocalDate lastNetDate = raw.stream()
                .map(MassProductionDTO::getDate)
                .filter(d -> d != null && !d.isAfter(today))
                .max(LocalDate::compareTo)
                .orElse(null);

        LocalDate lastActualDate = massProductionRepo.findAll().stream()
                .filter(r -> r.getActualMadeTea() != null && r.getActualMadeTea() > 0)
                .map(MassProduction::getDate)
                .filter(d -> d != null && !d.isAfter(today))
                .max(LocalDate::compareTo)
                .orElse(null);

        model.addAttribute("toDateNetReceived", round(toDateNetReceived));
        model.addAttribute("toDateActualMade", round(toDateActualMade));
        model.addAttribute("todayDate", today);
        model.addAttribute("lastNetDate", lastNetDate);
        model.addAttribute("lastActualDate", lastActualDate);

        return "mass_production";
    }

    // ✅ FIX #2: New endpoint to update estimated amount
    @PostMapping("/update-estimated-amount")
    public String updateEstimatedAmount(@RequestParam String date, @RequestParam Double estimatedAmount,
                                        HttpSession session, RedirectAttributes ra){
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_MASS_PRODUCTION_SET")) {
            ra.addFlashAttribute("error", "You don't have permission to update mass production figures.");
            return "redirect:/mass-production";
        }
        LocalDate d = parseDateOrNull(date);
        if (d == null) {
            ra.addFlashAttribute("error", "Invalid date format.");
            return "redirect:/mass-production";
        }
        MassProduction r = massProductionRepo.findByDate(d).orElse(new MassProduction());
        r.setDate(d);
        r.setEstimatedAmount(estimatedAmount != null ? estimatedAmount : 0);
        massProductionRepo.save(r);
        return "redirect:/mass-production?success";
    }

    @PostMapping("/update-actual-tea")
    public String updateActualTea(@RequestParam String date, @RequestParam Double actual,
                                  HttpSession session, RedirectAttributes ra){
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_MASS_PRODUCTION_SET")) {
            ra.addFlashAttribute("error", "You don't have permission to update mass production figures.");
            return "redirect:/mass-production";
        }
        LocalDate d = parseDateOrNull(date);
        if (d == null) {
            ra.addFlashAttribute("error", "Invalid date format.");
            return "redirect:/mass-production";
        }
        MassProduction r = massProductionRepo.findByDate(d).orElse(new MassProduction());
        r.setDate(d);
        r.setActualMadeTea(actual != null ? actual : 0);
        massProductionRepo.save(r);
        return "redirect:/mass-production?success";
    }

    @GetMapping("/qa/blend-balance")
    public String viewBlendBalance(
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            HttpSession session, Model model) {

        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        List<BlendBalance> allBalances = blendBalanceRepo.findAll();

        LocalDate parsedStart = parseDateOrNull(startDate);
        LocalDate parsedEnd = parseDateOrNull(endDate);
        if (parsedStart != null && parsedEnd != null) {
            allBalances = allBalances.stream()
                    .filter(b -> {
                        LocalDate d = (b.getEntryDate() != null) ? b.getEntryDate() : LocalDate.now();
                        return !d.isBefore(parsedStart) && !d.isAfter(parsedEnd);

                    })
                    .collect(Collectors.toList());
        }

        List<Map<String, Object>> liveHistory = new ArrayList<>();
        for (BlendBalance b : allBalances) {
            Map<String, Object> row = new HashMap<>();
            row.put("blendId", b.getBlendId());

            Map<String, Double> currentWeights = new HashMap<>();
            double totalRowCurrent = 0.0;
            for (String grade : ALL_GRADES) {
                double original = getGradeValueFromBalance(b, grade);
                double used = Optional.ofNullable(blendingRepo.sumQuantityByBatchAndGrade(b.getBlendId(), grade)).orElse(0.0);
                if (grade.equals("REFUSE")) {
                    used += Optional.ofNullable(blendingRepo.sumQuantityByBatchAndGrade(b.getBlendId(), "REFUSEDTEA")).orElse(0.0);
                }
                double current = Math.max(0, original - used);
                currentWeights.put(grade, round(current));
                row.put(grade + "_orig", original);
                totalRowCurrent += current;
            }
            row.put("weights", currentWeights);
            row.put("totalCurrent", round(totalRowCurrent));

            // Fix 2: build compact "GRADE: value (Orig: x)" comma-separated summary,
            // omitting any grade whose current value is 0
            StringBuilder summary = new StringBuilder();
            for (String grade : ALL_GRADES) {
                double current = currentWeights.get(grade);
                if (current > 0) {
                    Object origObj = row.get(grade + "_orig");
                    double orig = (origObj instanceof Number) ? ((Number) origObj).doubleValue() : 0.0;
                    if (summary.length() > 0) summary.append(", ");
                    summary.append(grade).append(": ").append(current)
                            .append(" (Orig: ").append(round(orig)).append(")");
                }
            }
            row.put("gradesSummary", summary.length() > 0 ? summary.toString() : "Fully depleted");

            liveHistory.add(row);
        }

        model.addAttribute("history", liveHistory);
        model.addAttribute("allBlends", blendingRepo.findAll());

        return "blend_balance_entry";
    }

    @PostMapping("/qa/save-blend-balance")
    public String saveManualBlend(@RequestParam Map<String, String> params, HttpSession session, RedirectAttributes redirectAttributes){
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_BLEND_BALANCE")) {
            redirectAttributes.addFlashAttribute("error", "You don't have permission to add blend balance entries.");
            return "redirect:/qa/blend-balance";
        }
        String blendId = params.get("blendId");
        if(blendId == null || blendId.trim().isEmpty()){
            redirectAttributes.addFlashAttribute("error", "Blend ID is required.");
            return "redirect:/qa/blend-balance";
        }

        BlendBalance e = new BlendBalance();
        e.setBlendId(blendId);
        e.setOp1(safeParse(params.get("op1")));
        e.setOpa(safeParse(params.get("opa")));
        e.setBop1(safeParse(params.get("bop1")));
        e.setPekoe(safeParse(params.get("pekoe")));
        e.setBop(safeParse(params.get("bop")));
        e.setBopf(safeParse(params.get("bopf")));
        e.setEb(safeParse(params.get("eb")));
        e.setFfsp(safeParse(params.get("ffsp")));
        e.setFfexs(safeParse(params.get("ffexs")));
        e.setBop1A(safeParse(params.get("bop1a")));
        e.setDust(safeParse(params.get("dust")));
        e.setBm(safeParse(params.get("bm")));
        e.setBp(safeParse(params.get("bp")));
        e.setRefusedTea(safeParse(params.get("refusedTea")));
        e.setGtBopf(safeParse(params.get("gtBopf")));
        e.setGtOp(safeParse(params.get("gtOp")));
        e.setGtOpa(safeParse(params.get("gtOpa")));

        blendBalanceRepo.save(e);
        return "redirect:/qa/blend-balance?success";
    }

    @PostMapping("/qa/reset-inventory")
    public String resetInventory(@RequestParam(required=false) String confirm, HttpSession session){
        if(!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        if(!"YES".equals(confirm)) return "redirect:/qa_dashboard?reset_cancelled";

        blendBalanceRepo.deleteAll();
        productionRepo.deleteAll();
        blendingRepo.deleteAll();
        stockProductionRepo.deleteAll();
        txRepo.deleteAll();
        return "redirect:/qa_dashboard?reset_success";
    }

    @GetMapping("/transactions")
    public String showTransactionsPage(HttpSession session, Model model) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        List<GradeTransaction> history = txRepo.findAll();
        history.sort(Comparator.comparing(GradeTransaction::getId).reversed());

        model.addAttribute("transactions", history);
        return "transactions";
    }

    @PostMapping("/qa/save-transaction")
    public String saveTransaction(@RequestParam Map<String, String> params, HttpSession session, RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        Admin admin = adminRepo.findByUsername(session.getAttribute("username").toString());
        if (admin == null || !permissionService.hasPermission(admin, "QA_GRADE_TRANSACTION")) {
            ra.addFlashAttribute("error", "You don't have permission to make grade transactions.");
            return "redirect:/transactions";
        }
        String sourceGrade = params.get("sourceGrade");
        double sourceQty = safeParse(params.get("sourceQty"));
        if (sourceGrade == null || sourceGrade.trim().isEmpty()) {
            ra.addFlashAttribute("error", "Failed: Source grade must be selected.");
            return "redirect:/transactions";
        }
        if (sourceQty <= 0) {
            ra.addFlashAttribute("error", "Failed: Source quantity must be greater than 0.");
            return "redirect:/transactions";
        }

        String sourceLotNumber = params.get("sourceLotNumber");
        if (sourceLotNumber == null || sourceLotNumber.trim().isEmpty()) {
            ra.addFlashAttribute("error", "Failed: A source lot must be selected.");
            return "redirect:/transactions";
        }

        double op1 = safeParse(params.get("op1"));
        double opa = safeParse(params.get("opa"));
        double bop1 = safeParse(params.get("bop1"));
        double pekoe = safeParse(params.get("pekoe"));
        double bop = safeParse(params.get("bop"));
        double bopf = safeParse(params.get("bopf"));
        double eb = safeParse(params.get("eb"));
        double ffsp = safeParse(params.get("ffsp"));
        double ffexs = safeParse(params.get("ffexs"));
        double bop1a = safeParse(params.get("bop1a"));
        double dust = safeParse(params.get("dust"));
        double bm = safeParse(params.get("bm"));
        double bp = safeParse(params.get("bp"));
        double refusedTea = safeParse(params.get("refusedTea"));
        double gtBopf = safeParse(params.get("gtBopf"));
        double gtOp = safeParse(params.get("gtOp"));
        double gtOpa = safeParse(params.get("gtOpa"));

        double[] targets = {op1, opa, bop1, pekoe, bop, bopf, eb, ffsp, ffexs, bop1a, dust, bm, bp, refusedTea, gtBopf, gtOp, gtOpa};
        for (double t : targets) {
            if (t < 0) {
                ra.addFlashAttribute("error", "Failed: Target grade quantities cannot be negative.");
                return "redirect:/transactions";
            }
        }

        Map<String, Double> lotStock = getStockLotsForGrade(sourceGrade);
        double availableAmount = lotStock.getOrDefault(sourceLotNumber, 0.0);

        if (sourceQty > availableAmount) {
            ra.addFlashAttribute("error", "Failed: Insufficient stock in lot " + sourceLotNumber + " for " + sourceGrade +
                    ". Available: " + availableAmount + "kg, Requested: " + sourceQty + "kg");
            return "redirect:/transactions";
        }

        GradeTransaction tx = new GradeTransaction();
        tx.setDate(LocalDate.now());
        tx.setTime(LocalTime.now());
        String officerName = params.get("officer");
        tx.setOfficer((officerName != null && !officerName.trim().isEmpty())
                ? officerName.trim()
                : (String) session.getAttribute("username"));

        tx.setSourceGrade(sourceGrade);
        tx.setSourceLotNumber(sourceLotNumber);
        tx.setSourceQty(round(sourceQty));

        tx.setOp1(round(op1));
        tx.setOpa(round(opa));
        tx.setBop1(round(bop1));
        tx.setPekoe(round(pekoe));
        tx.setBop(round(bop));
        tx.setBopf(round(bopf));
        tx.setEb(round(eb));
        tx.setFfsp(round(ffsp));
        tx.setFfexs(round(ffexs));
        tx.setBop1A(round(bop1a));
        tx.setDust(round(dust));
        tx.setBm(round(bm));
        tx.setBp(round(bp));
        tx.setRefusedTea(round(refusedTea));
        tx.setGtBopf(round(gtBopf));
        tx.setGtOp(round(gtOp));
        tx.setGtOpa(round(gtOpa));

        txRepo.save(tx);
        return "redirect:/transactions?success";
    }

    @GetMapping("/api/qa/record-counts")
    @ResponseBody
    public Map<String, Long> getRecordCounts(HttpSession session) {
        Map<String, Long> activity = new HashMap<>();
        if (session.getAttribute("role") != null) {
            LocalDate threeDaysAgo = LocalDate.now().minusDays(3);
            long weighing = waitingRepo.findAll().stream()
                    .filter(r -> r.getDate() != null && !r.getDate().isBefore(threeDaysAgo))
                    .count();
            long withering = witheringRepo.findAll().stream()
                    .filter(r -> r.getDate() != null && !r.getDate().isBefore(threeDaysAgo))
                    .count();
            long rolling = rollingRepo.findAll().stream()
                    .filter(r -> r.getEntryDate() != null && !r.getEntryDate().isBefore(threeDaysAgo))
                    .count();
            long drying = productionRepo.findAll().stream()
                    .filter(r -> r.getProductionDate() != null && !r.getProductionDate().isBefore(threeDaysAgo))
                    .filter(r -> "DRYING".equals(r.getStatus()) || "PENDING".equals(r.getStatus()) || "APPROVED".equals(r.getStatus()) || "CONSOLIDATED".equals(r.getStatus()))
                    .count();
            activity.put("weighing", weighing);
            activity.put("withering", withering);
            activity.put("rolling", rolling);
            activity.put("drying", drying);
        }

        return activity;
    }
    // =================================================================
    // WITHERING: DELETE / EDIT
    // =================================================================
    private boolean isBatchRolled(String batchId) {
        String target = batchId.trim();
        return rollingRepo.findAll().stream()
                .map(RollingPoint::getBatchId).filter(Objects::nonNull)
                .flatMap(id -> BatchIdUtils.splitSubBatchIds(id).stream())
                .anyMatch(s -> s.trim().equals(target));
    }
    private RollingPoint findRollingContaining(String batchId) {
        String target = batchId.trim();
        return rollingRepo.findAll().stream()
                .filter(r -> r.getBatchId() != null && BatchIdUtils.splitSubBatchIds(r.getBatchId())
                        .stream().anyMatch(s -> s.trim().equals(target)))
                .findFirst().orElse(null);
    }

    @PostMapping("/qa/withering/delete")
    public String deleteWithering(@RequestParam String batchId, HttpSession session, RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_DELETE_WITHERING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to delete withering records.");
            return "redirect:/qa-withering-records";
        }
        if (isBatchRolled(batchId)) {
            ra.addFlashAttribute("error", "Batch " + batchId + " has already been rolled. Delete its rolling record first.");
            return "redirect:/qa-withering-records";
        }
        List<WitheringPoint> rows = witheringRepo.findAll().stream()
                .filter(w -> w.getBatchId() != null && w.getBatchId().trim().equals(batchId.trim()))
                .collect(Collectors.toList());
        if (rows.isEmpty()) {
            ra.addFlashAttribute("error", "No withering record found for batch " + batchId);
            return "redirect:/qa-withering-records";
        }
        witheringRepo.deleteAll(rows);

        NotificationEvent ev = new NotificationEvent();
        ev.setEventType("WITHERING_DELETED");
        ev.setMessage(username + " deleted the withering record for batch " + batchId + ". It is available for re-entry.");
        notificationRepo.save(ev);

        ra.addFlashAttribute("successMessage", "Withering record deleted. Batch " + batchId + " can be processed again.");
        return "redirect:/qa-withering-records";
    }

    private String replaceBatchToken(String joinedId, String oldToken, String newToken) {
        if (joinedId == null || joinedId.isBlank()) return joinedId;
        List<String> tokens = BatchIdUtils.splitSubBatchIds(joinedId);
        boolean changed = false;
        List<String> updated = new ArrayList<>();
        for (String t : tokens) {
            if (t.equals(oldToken)) {
                updated.add(newToken);
                changed = true;
            } else {
                updated.add(t);
            }
        }
        return changed ? String.join(" + ", updated) : joinedId;
    }

    private void syncSingleTokenAcrossChain(String oldToken, String newToken) {
        if (oldToken == null || newToken == null || oldToken.isBlank() || newToken.isBlank() || oldToken.equals(newToken)) {
            return;
        }
        List<WaitingPoint> waitingRows = waitingRepo.findByBatchId(oldToken);
        if (waitingRows != null && !waitingRows.isEmpty()) {
            for (WaitingPoint wp : waitingRows) {
                wp.setBatchId(newToken);
            }
            waitingRepo.saveAll(waitingRows);
        }

        List<WitheringPoint> witheringRows = witheringRepo.findAll().stream()
                .filter(w -> w.getBatchId() != null && w.getBatchId().trim().equals(oldToken))
                .collect(Collectors.toList());
        if (!witheringRows.isEmpty()) {
            for (WitheringPoint w : witheringRows) {
                w.setBatchId(newToken);
            }
            witheringRepo.saveAll(witheringRows);
        }
    }

    private void syncBatchIdAcrossChain(String oldBatchId, String newBatchId) {
        if (oldBatchId == null || newBatchId == null) return;
        String oldTrim = oldBatchId.trim();
        String newTrim = newBatchId.trim();
        if (oldTrim.isEmpty() || newTrim.isEmpty() || oldTrim.equals(newTrim)) return;

        List<String> oldTokens = BatchIdUtils.splitSubBatchIds(oldTrim);
        List<String> newTokens = BatchIdUtils.splitSubBatchIds(newTrim);

        if (oldTokens.size() == 1 && newTokens.size() == 1) {
            syncSingleTokenAcrossChain(oldTokens.get(0), newTokens.get(0));

            List<RollingPoint> rollingToUpdate = rollingRepo.findAll().stream()
                    .filter(r -> r.getBatchId() != null && BatchIdUtils.splitSubBatchIds(r.getBatchId()).contains(oldTokens.get(0)))
                    .collect(Collectors.toList());
            for (RollingPoint rp : rollingToUpdate) {
                rp.setBatchId(replaceBatchToken(rp.getBatchId(), oldTokens.get(0), newTokens.get(0)));
            }
            if (!rollingToUpdate.isEmpty()) rollingRepo.saveAll(rollingToUpdate);

            List<ProductionBatch> prodToUpdate = productionRepo.findAll().stream()
                    .filter(pb -> pb.getProductionId() != null && BatchIdUtils.splitSubBatchIds(pb.getProductionId()).contains(oldTokens.get(0)))
                    .collect(Collectors.toList());
            for (ProductionBatch pb : prodToUpdate) {
                pb.setProductionId(replaceBatchToken(pb.getProductionId(), oldTokens.get(0), newTokens.get(0)));
            }
            if (!prodToUpdate.isEmpty()) productionRepo.saveAll(prodToUpdate);
        } else if (oldTokens.size() == newTokens.size()) {
            for (int i = 0; i < oldTokens.size(); i++) {
                syncSingleTokenAcrossChain(oldTokens.get(i), newTokens.get(i));
            }
            for (RollingPoint rp : rollingRepo.findAll()) {
                if (rp.getBatchId() != null && rp.getBatchId().trim().equals(oldTrim)) {
                    rp.setBatchId(newTrim);
                    rollingRepo.save(rp);
                }
            }
            for (ProductionBatch pb : productionRepo.findAll()) {
                if (pb.getProductionId() != null && pb.getProductionId().trim().equals(oldTrim)) {
                    pb.setProductionId(newTrim);
                    productionRepo.save(pb);
                }
            }
        } else {
            if (newTokens.size() == 1) {
                for (String ot : oldTokens) {
                    syncSingleTokenAcrossChain(ot, newTrim);
                }
            }
            for (RollingPoint rp : rollingRepo.findAll()) {
                if (rp.getBatchId() != null && rp.getBatchId().trim().equals(oldTrim)) {
                    rp.setBatchId(newTrim);
                    rollingRepo.save(rp);
                }
            }
            for (ProductionBatch pb : productionRepo.findAll()) {
                if (pb.getProductionId() != null && pb.getProductionId().trim().equals(oldTrim)) {
                    pb.setProductionId(newTrim);
                    productionRepo.save(pb);
                }
            }
        }
    }

    @PostMapping("/qa/withering/update")
    @Transactional
    public String updateWithering(@RequestParam(required = false) String originalBatchId,
                                  @RequestParam(required = false) String newBatchId,
                                  @RequestParam(required = false) String batchId,
                                  @RequestParam String officerName,
                                  @RequestParam(required = false) String labors,
                                  @RequestParam(required = false) String startTime,
                                  @RequestParam(required = false) String endTime,
                                  @RequestParam Double witheredWeight,
                                  HttpSession session, RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_EDIT_WITHERING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to edit withering records.");
            return "redirect:/qa-withering-records";
        }
        String oldId = (originalBatchId != null && !originalBatchId.isBlank())
                ? originalBatchId.trim()
                : (batchId != null ? batchId.trim() : "");
        String targetId = (newBatchId != null && !newBatchId.isBlank())
                ? newBatchId.trim()
                : oldId;

        if (oldId.isEmpty() || targetId.isEmpty()) {
            ra.addFlashAttribute("error", "Batch ID cannot be empty.");
            return "redirect:/qa-withering-records";
        }
        if (targetId.contains("+")) {
            ra.addFlashAttribute("error", "Withering Batch ID cannot contain '+'.");
            return "redirect:/qa-withering-records";
        }

        List<WitheringPoint> rows = witheringRepo.findAll().stream()
                .filter(w -> w.getBatchId() != null && w.getBatchId().trim().equals(oldId))
                .collect(Collectors.toList());
        if (rows.isEmpty() || witheredWeight == null || witheredWeight <= 0) {
            ra.addFlashAttribute("error", "Record not found, or weight is not a positive number.");
            return "redirect:/qa-withering-records";
        }

        boolean batchChanged = !targetId.equals(oldId);
        if (batchChanged) {
            boolean targetExistsInWithering = witheringRepo.findAll().stream()
                    .anyMatch(w -> w.getBatchId() != null && w.getBatchId().trim().equals(targetId));
            if (targetExistsInWithering) {
                ra.addFlashAttribute("error", "Batch ID '" + targetId + "' already exists in Withering records.");
                return "redirect:/qa-withering-records";
            }
            if (!waitingRepo.findByBatchId(oldId).isEmpty() && !waitingRepo.findByBatchId(targetId).isEmpty()) {
                ra.addFlashAttribute("error", "Batch ID '" + targetId + "' already exists in Weighing records.");
                return "redirect:/qa-withering-records";
            }
        }

        double oldWeight = rows.stream().mapToDouble(w -> w.getWitheredWeight() != null ? w.getWitheredWeight() : 0).sum();
        boolean weightChanged = Math.abs(round(witheredWeight) - round(oldWeight)) > 0.005;
        if (weightChanged && isBatchRolled(oldId)) {
            ra.addFlashAttribute("error", "Withered weight can't be changed after rolling has started. Delete the rolling record first.");
            return "redirect:/qa-withering-records";
        }
        RollingPoint rolling = null;
        double newRollingIn = 0.0;
        if (weightChanged) {
            rolling = findRollingContaining(oldId);
            if (rolling != null) {
                for (String sub : BatchIdUtils.splitSubBatchIds(rolling.getBatchId())) {
                    final String s = sub.trim();
                    if (s.equals(oldId)) {
                        newRollingIn += witheredWeight;
                    } else {
                        newRollingIn += witheringRepo.findAll().stream()
                                .filter(w -> w.getBatchId() != null && w.getBatchId().trim().equals(s))
                                .mapToDouble(w -> w.getWitheredWeight() != null ? w.getWitheredWeight() : 0.0)
                                .sum();
                    }
                }
                newRollingIn = round(newRollingIn);
                double rolledOut = rolling.getWeightOut() != null ? rolling.getWeightOut() : 0.0;
                if (newRollingIn < rolledOut) {
                    ra.addFlashAttribute("error", "Corrected weight would make the rolling Weight In (" + newRollingIn
                            + " kg) lower than the rolling output already recorded (" + round(rolledOut) + " kg). Fix the rolling record first.");
                    return "redirect:/qa-withering-records";
                }
            }
        }

        String duration = null;
        if (startTime != null && !startTime.isBlank() && endTime != null && !endTime.isBlank()) {
            try {
                long mins = java.time.temporal.ChronoUnit.MINUTES.between(LocalTime.parse(startTime), LocalTime.parse(endTime));
                if (mins < 0) mins += 24 * 60;
                duration = String.format("%dh %02dm", mins / 60, mins % 60);
            } catch (Exception ignored) { }
        }

        for (int i = 0; i < rows.size(); i++) {
            WitheringPoint w = rows.get(i);
            w.setOfficerName(officerName.trim());
            w.setLabors(labors);
            if (duration != null) { w.setStartTime(startTime); w.setEndTime(endTime); w.setTimeTaken(duration); }
            if (weightChanged) {
                w.setWitheredWeight(i == 0 ? round(witheredWeight) : 0.0);
            }
            witheringRepo.save(w);
        }
        if (rolling != null) {
            rolling.setWeightIn(newRollingIn);
            rolling.setProcessLoss(round(newRollingIn - (rolling.getWeightOut() != null ? rolling.getWeightOut() : 0.0)));
            rollingRepo.save(rolling);
        }
        if (batchChanged) {
            syncBatchIdAcrossChain(oldId, targetId);
            resyncWitheringIntake(targetId);
        }

        NotificationEvent ev = new NotificationEvent();
        ev.setEventType("WITHERING_CORRECTION");
        ev.setMessage(username + " edited withering record for batch " + targetId
                + (batchChanged ? " (Batch ID: '" + oldId + "' -> '" + targetId + "')" : "")
                + (weightChanged ? ": withered " + round(oldWeight) + "kg -> " + round(witheredWeight) + "kg" : ""));
        notificationRepo.save(ev);

        ra.addFlashAttribute("successMessage", "Withering record updated.");
        return "redirect:/qa-withering-records";
    }

    // =================================================================
    // ROLLING: DELETE / EDIT
    // =================================================================
    private ProductionBatch findProductionFor(RollingPoint rp) {
        String bid = rp.getBatchId() != null ? rp.getBatchId().trim() : null;
        ProductionBatch pb = null;
        if (bid != null && !bid.isEmpty()) {
            pb = productionRepo.findByProductionIdAndRollingDate(bid, rp.getRollingDate()).orElse(null);
        }
        if (pb == null && rp.getLotNumber() != null && !rp.getLotNumber().isBlank()) {
            pb = productionRepo.findTopByLotNumberAndRollingDateOrderByIdDesc(rp.getLotNumber().trim(), rp.getRollingDate()).orElse(null);
        }
        return pb;
    }
    private boolean isUsedInBlending(ProductionBatch pb) {
        if (pb == null) return false;
        for (String g : ALL_GRADES) {
            if (Optional.ofNullable(blendingRepo.sumQuantityByBatchAndGrade(pb.getLotNumber(), g)).orElse(0.0) > 0) return true;
        }
        return false;
    }

    private boolean isLocked(ProductionBatch pb) {
        if (pb == null) return false;
        if ("APPROVED".equals(pb.getStatus()) || "CONSOLIDATED".equals(pb.getStatus())) return true;
        for (String g : ALL_GRADES) {
            if (Optional.ofNullable(blendingRepo.sumQuantityByBatchAndGrade(pb.getLotNumber(), g)).orElse(0.0) > 0) return true;
        }
        return false;
    }

    @PostMapping("/qa/rolling/delete")
    public String deleteRolling(@RequestParam String batchId, HttpSession session, RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_DELETE_ROLLING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to delete rolling records.");
            return "redirect:/qa-rolling-records";
        }
        RollingPoint rp = rollingRepo.findByBatchId(batchId.trim()).orElse(null);
        if (rp == null) {
            ra.addFlashAttribute("error", "No rolling record found for batch " + batchId);
            return "redirect:/qa-rolling-records";
        }
        ProductionBatch pb = findProductionFor(rp);
        if (isLocked(pb)) {
            ra.addFlashAttribute("error", "Batch " + batchId + " is approved or already used in blending, so it can't be deleted.");
            return "redirect:/qa-rolling-records";
        }
        if (pb != null) productionRepo.delete(pb);
        rollingRepo.delete(rp);

        NotificationEvent ev = new NotificationEvent();
        ev.setEventType("ROLLING_DELETED");
        ev.setMessage(username + " deleted the rolling record for batch " + batchId
                + (pb != null ? " and its drying record" : "") + ". The batch is available for rolling again.");
        notificationRepo.save(ev);
        ra.addFlashAttribute("successMessage", "Rolling record deleted. Batch " + batchId + " can be rolled again.");
        return "redirect:/qa-rolling-records";
    }

    @PostMapping("/qa/rolling/update")
    @Transactional
    public String updateRolling(@RequestParam(required = false) String originalBatchId,
                                @RequestParam(required = false) String newBatchId,
                                @RequestParam(required = false) String batchId,
                                @RequestParam(required = false) String rollingDate,
                                @RequestParam String officerName,
                                @RequestParam(required = false) Double dhool1, @RequestParam(required = false) Double dhool2,
                                @RequestParam(required = false) Double dhool3, @RequestParam(required = false) Double bigBulk,
                                @RequestParam(required = false) Double rainfall,
                                @RequestParam(required = false) String weatherCondition,
                                HttpSession session, RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_EDIT_ROLLING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to edit rolling records.");
            return "redirect:/qa-rolling-records";
        }
        String oldId = (originalBatchId != null && !originalBatchId.isBlank())
                ? originalBatchId.trim()
                : (batchId != null ? batchId.trim() : "");
        String targetId = (newBatchId != null && !newBatchId.isBlank())
                ? newBatchId.trim()
                : oldId;
        if (oldId.isEmpty() || targetId.isEmpty()) {
            ra.addFlashAttribute("error", "Batch ID cannot be empty.");
            return "redirect:/qa-rolling-records";
        }

        RollingPoint rp = rollingRepo.findFirstByBatchId(oldId).orElse(null);
        if (rp == null) {
            ra.addFlashAttribute("error", "No rolling record found for batch " + oldId);
            return "redirect:/qa-rolling-records";
        }
        ProductionBatch pb = findProductionFor(rp);
        boolean batchChanged = !targetId.equals(oldId);

        if (batchChanged) {
            if (rollingRepo.findFirstByBatchId(targetId).isPresent()) {
                ra.addFlashAttribute("error", "Batch ID '" + targetId + "' already exists in Rolling records.");
                return "redirect:/qa-rolling-records";
            }
        }

        double d1 = dhool1 != null ? dhool1 : 0, d2 = dhool2 != null ? dhool2 : 0;
        double d3 = dhool3 != null ? dhool3 : 0, bb = bigBulk != null ? bigBulk : 0;
        double total = d1 + d2 + d3 + bb;
        double in = rp.getWeightIn() != null ? rp.getWeightIn() : 0;
        if (total <= 0 || total > in) {
            ra.addFlashAttribute("error", "Total output must be above 0 and not exceed weight in (" + round(in) + " kg).");
            return "redirect:/qa-rolling-records";
        }

        boolean outputChanged = Math.abs(total - (rp.getWeightOut() != null ? rp.getWeightOut() : 0)) > 0.005;
        boolean dhoolsChanged = Math.abs(round(d1) - round(nz(rp.getDhool1()))) > 0.005
                || Math.abs(round(d2) - round(nz(rp.getDhool2()))) > 0.005
                || Math.abs(round(d3) - round(nz(rp.getDhool3()))) > 0.005
                || Math.abs(round(bb) - round(nz(rp.getBigBulk()))) > 0.005;
        String newWeather = weatherCondition != null && !weatherCondition.isBlank() ? weatherCondition.trim() : "N/A";
        String oldWeather = rp.getWeatherCondition() != null && !rp.getWeatherCondition().isBlank() ? rp.getWeatherCondition().trim() : "N/A";
        double newRain = rainfall != null ? rainfall : 0.0;
        double oldRain = rp.getRainfall() != null ? rp.getRainfall() : 0.0;
        String currentOfficer = (rp.getOfficerName() != null && !rp.getOfficerName().isBlank())
                ? rp.getOfficerName() : (rp.getRollingOfficer() != null ? rp.getRollingOfficer() : "");
        boolean nonBatchChanged = dhoolsChanged
                || !officerName.trim().equals(currentOfficer.trim())
                || Math.abs(newRain - oldRain) > 0.005
                || !newWeather.equals(oldWeather);

        LocalDate parsedRollingDate = null;
        if (rollingDate != null && !rollingDate.isBlank()) {
            try {
                parsedRollingDate = LocalDate.parse(rollingDate.trim());
            } catch (Exception e) {
                ra.addFlashAttribute("error", "Invalid rolling date format.");
                return "redirect:/qa-rolling-records";
            }
        }
        boolean dateChanged = parsedRollingDate != null && !parsedRollingDate.equals(rp.getRollingDate());

        if (isLocked(pb) && (!batchChanged && !dateChanged || nonBatchChanged)) {
            ra.addFlashAttribute("error", "Batch " + oldId + " is approved or already used in blending, so rolling weights/details can't be edited (only Batch ID and Rolling Date can be corrected).");
            return "redirect:/qa-rolling-records";
        }

        double drySum = nz(rp.getDryD1()) + nz(rp.getDryD2()) + nz(rp.getDryD3()) + nz(rp.getDryBigBulk());
        if (rp.isDryingCompleted() && outputChanged && round(drySum) > round(total)) {
            ra.addFlashAttribute("error", "New rolled total (" + round(total) + " kg) cannot be less than recorded dry output (" + round(drySum) + " kg).");
            return "redirect:/qa-rolling-records";
        }

        double oldOut = rp.getWeightOut() != null ? rp.getWeightOut() : 0;
        if (!isLocked(pb)) {
            rp.setOfficerName(officerName.trim());
            rp.setRollingOfficer(officerName.trim());
            rp.setDhool1(round(d1)); rp.setDhool2(round(d2)); rp.setDhool3(round(d3)); rp.setBigBulk(round(bb));
            rp.setWeightOut(round(total));
            rp.setProcessLoss(round(in - total));
            if (rp.isDryingCompleted() && outputChanged) {
                rp.setDryLoss(round(total - drySum));
            }
            rp.setRainfall(newRain);
            rp.setWeatherCondition(newWeather);
            rollingRepo.save(rp);

            if (pb != null) {
                pb.setDhool1(rp.getDhool1()); pb.setDhool2(rp.getDhool2());
                pb.setDhool3(rp.getDhool3()); pb.setBigBulk(rp.getBigBulk());
                pb.setDryingOfficer(rp.getOfficerName());
                if (rp.isDryingCompleted() && outputChanged) {
                    pb.setDryingLoss(rp.getDryLoss());
                }
                productionRepo.save(pb);
            }
        }

        if (dateChanged) {
            rp.setRollingDate(parsedRollingDate);
            rollingRepo.save(rp);
            if (pb != null) {
                pb.setRollingDate(parsedRollingDate);
                productionRepo.save(pb);
            }
        }

        if (batchChanged) {
            syncBatchIdAcrossChain(oldId, targetId);
        }

        NotificationEvent ev = new NotificationEvent();
        ev.setEventType("ROLLING_CORRECTION");
        ev.setMessage(username + " edited rolling record for batch " + targetId
                + (batchChanged ? " (Batch ID: '" + oldId + "' -> '" + targetId + "')" : "")
                + (dateChanged ? " (Date: " + parsedRollingDate + ")" : "")
                + (!isLocked(pb) && outputChanged ? ": output " + round(oldOut) + "kg -> " + round(total) + "kg" : ""));
        notificationRepo.save(ev);
        ra.addFlashAttribute("successMessage", "Rolling record updated.");
        return "redirect:/qa-rolling-records";
    }

    // =================================================================
    // DRYING: EDIT / RESET
    // =================================================================
    private double nz(Double d) { return d != null ? d : 0.0; }

    private RollingPoint findRollingFor(ProductionBatch pb) {
        if (pb.getProductionId() == null || pb.getProductionId().isBlank()) return null;
        return rollingRepo.findFirstByBatchId(pb.getProductionId().trim()).orElse(null);
    }

    @GetMapping("/api/qa/drying/{id}/values")
    @ResponseBody
    public ResponseEntity<?> getDryingValues(@PathVariable Long id, HttpSession session) {
        if (!"QA".equals(session.getAttribute("role"))) return ResponseEntity.status(401).build();
        ProductionBatch pb = productionRepo.findById(id).orElse(null);
        if (pb == null) return ResponseEntity.notFound().build();
        RollingPoint rp = findRollingFor(pb);
        Map<String, Object> v = new HashMap<>();
        v.put("productionId", pb.getProductionId() != null ? pb.getProductionId() : "");
        v.put("lotNumber", pb.getLotNumber() != null ? pb.getLotNumber() : "");
        v.put("dryingDate", pb.getDryingDate() != null ? pb.getDryingDate().toString() : "");
        v.put("status", pb.getStatus() != null ? pb.getStatus() : "");
        v.put("lotLocked", "CONSOLIDATED".equals(pb.getStatus()) || pb.getStockProductionId() != null || isUsedInBlending(pb));
        if (rp != null) {
            v.put("inlet", rp.getInletTemperature());
            v.put("outlet", rp.getOutletTemperature());
            v.put("m1", rp.getMoistureD1()); v.put("m2", rp.getMoistureD2());
            v.put("m3", rp.getMoistureD3()); v.put("mbb", rp.getMoistureBB());
            v.put("d1", rp.getDryD1()); v.put("d2", rp.getDryD2());
            v.put("d3", rp.getDryD3()); v.put("bb", rp.getDryBigBulk());
            v.put("rolledTotal", round(nz(rp.getDhool1()) + nz(rp.getDhool2()) + nz(rp.getDhool3()) + nz(rp.getBigBulk())));
        } else {
            v.put("inlet", pb.getInletTemperature());
            v.put("outlet", pb.getOutletTemperature());
            v.put("m1", pb.getMoistureD1()); v.put("m2", pb.getMoistureD2());
            v.put("m3", pb.getMoistureD3()); v.put("mbb", pb.getMoistureBB());
            v.put("d1", pb.getDryDhool1()); v.put("d2", pb.getDryDhool2());
            v.put("d3", pb.getDryDhool3()); v.put("bb", pb.getDryBigBulk());
            v.put("rolledTotal", round(nz(pb.getDhool1()) + nz(pb.getDhool2()) + nz(pb.getDhool3()) + nz(pb.getBigBulk())));
        }
        return ResponseEntity.ok(v);
    }

    private String applyDryingBatchAndLotEdit(ProductionBatch pb, RollingPoint rp,
                                              String submittedProdId, String submittedLotNumber) {
        String oldProdId = pb.getProductionId() != null ? pb.getProductionId().trim() : "";
        String newProdId = submittedProdId != null ? submittedProdId.trim() : "";
        if (newProdId.isEmpty()) {
            return "Batch No cannot be empty.";
        }

        String oldLot = pb.getLotNumber() != null ? pb.getLotNumber().trim() : "";
        String newLot = submittedLotNumber != null ? BatchIdUtils.normalizeLotNumber(submittedLotNumber) : "";
        if (newLot == null || newLot.isEmpty()) {
            return "Lot ID cannot be empty.";
        }

        boolean prodIdChanged = !newProdId.equals(oldProdId);
        boolean lotChanged = !newLot.equalsIgnoreCase(oldLot);

        if (prodIdChanged) {
            if (!oldProdId.isEmpty() && rollingRepo.findFirstByBatchId(newProdId).isPresent()) {
                return "Batch No '" + newProdId + "' already exists in Rolling records.";
            }
        }
        if (lotChanged) {
            boolean lotLocked = "CONSOLIDATED".equals(pb.getStatus())
                    || pb.getStockProductionId() != null
                    || isUsedInBlending(pb);
            if (lotLocked) {
                return "Lot ID cannot be changed after consolidation or blending.";
            }
        }

        if (prodIdChanged) {
            if (!oldProdId.isEmpty()) {
                syncBatchIdAcrossChain(oldProdId, newProdId);
            } else {
                pb.setProductionId(newProdId);
                productionRepo.save(pb);
            }
        }

        if (lotChanged) {
            pb.setLotNumber(newLot);
            productionRepo.save(pb);
            if (rp != null) {
                rp.setLotNumber(newLot);
                rp.setProductionLotNo(newLot);
                rollingRepo.save(rp);
            }
            for (String subId : BatchIdUtils.splitSubBatchIds(newProdId)) {
                List<WitheringPoint> wRows = witheringRepo.findAll().stream()
                        .filter(w -> w.getBatchId() != null && w.getBatchId().trim().equals(subId))
                        .collect(Collectors.toList());
                for (WitheringPoint w : wRows) {
                    w.setProductionLotNo(newLot);
                }
                if (!wRows.isEmpty()) {
                    witheringRepo.saveAll(wRows);
                }
            }
        }
        return null;
    }

    @PostMapping("/qa/drying/update-batch")
    @Transactional
    public String updateDryingBatchAndLot(@RequestParam Long id,
                                          @RequestParam String productionId,
                                          @RequestParam String lotNumber,
                                          HttpSession session, RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_EDIT_DRYING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to edit drying records.");
            return "redirect:/qa-drying-records";
        }
        ProductionBatch pb = productionRepo.findById(id).orElse(null);
        if (pb == null) {
            ra.addFlashAttribute("error", "Drying record was not found.");
            return "redirect:/qa-drying-records";
        }
        RollingPoint rp = findRollingFor(pb);
        String oldProdId = pb.getProductionId() != null ? pb.getProductionId().trim() : "";
        String oldLot = pb.getLotNumber() != null ? pb.getLotNumber().trim() : "";

        String err = applyDryingBatchAndLotEdit(pb, rp, productionId, lotNumber);
        if (err != null) {
            ra.addFlashAttribute("error", err);
            return "redirect:/qa-drying-records";
        }

        NotificationEvent ev = new NotificationEvent();
        ev.setEventType("DRYING_CORRECTION");
        ev.setMessage(username + " edited Batch/Lot ID in QA Drying: Batch '" + oldProdId + "' -> '"
                + pb.getProductionId() + "', Lot '" + oldLot + "' -> '" + pb.getLotNumber() + "'");
        notificationRepo.save(ev);
        ra.addFlashAttribute("successMessage", "Batch/Lot ID updated.");
        return "redirect:/qa-drying-records";
    }

    @PostMapping("/qa/drying/update")
    @Transactional
    public String updateDrying(@RequestParam Long id,
                               @RequestParam(required = false) String productionId,
                               @RequestParam(required = false) String lotNumber,
                               @RequestParam(required = false) String dryingDate,
                               @RequestParam Double inletTemp, @RequestParam Double outletTemp,
                               @RequestParam Double m1, @RequestParam Double m2,
                               @RequestParam Double m3, @RequestParam Double mbb,
                               @RequestParam Double d1, @RequestParam Double d2,
                               @RequestParam Double d3, @RequestParam Double bb,
                               HttpSession session, RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_EDIT_DRYING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to edit drying records.");
            return "redirect:/qa-drying-records";
        }
        ProductionBatch pb = productionRepo.findById(id).orElse(null);
        RollingPoint rp = (pb != null) ? findRollingFor(pb) : null;
        if (pb == null || rp == null) {
            ra.addFlashAttribute("error", "Drying record or its rolling record was not found.");
            return "redirect:/qa-drying-records";
        }

        boolean moistureBad = false;
        for (double m : new double[]{m1, m2, m3, mbb}) if (m < 0 || m > 100) moistureBad = true;
        if (moistureBad) {
            ra.addFlashAttribute("error", "Moisture values must be between 0 and 100.");
            return "redirect:/qa-drying-records";
        }
        boolean editableStatus = "PENDING".equals(pb.getStatus())
                || "DRYING".equals(pb.getStatus())
                || "APPROVED".equals(pb.getStatus())
                || "CONSOLIDATED".equals(pb.getStatus());
        if (!editableStatus || isUsedInBlending(pb)) {
            ra.addFlashAttribute("error", "Rejected or already-blended batches cannot be edited.");
            return "redirect:/qa-drying-records";
        }
        double rolled = nz(rp.getDhool1()) + nz(rp.getDhool2()) + nz(rp.getDhool3()) + nz(rp.getBigBulk());
        double dryTotal = d1 + d2 + d3 + bb;
        if (dryTotal > rolled) {
            ra.addFlashAttribute("error", "Dry output (" + round(dryTotal) + " kg) can't exceed rolled total (" + round(rolled) + " kg).");
            return "redirect:/qa-drying-records";
        }

        String targetProdId = (productionId != null && !productionId.isBlank()) ? productionId : pb.getProductionId();
        String targetLot = (lotNumber != null && !lotNumber.isBlank()) ? lotNumber : pb.getLotNumber();
        String idErr = applyDryingBatchAndLotEdit(pb, rp, targetProdId, targetLot);
        if (idErr != null) {
            ra.addFlashAttribute("error", idErr);
            return "redirect:/qa-drying-records";
        }

        double oldDry = nz(rp.getDryD1()) + nz(rp.getDryD2()) + nz(rp.getDryD3()) + nz(rp.getDryBigBulk());

        rp.setInletTemperature(inletTemp);
        rp.setOutletTemperature(outletTemp);
        rp.setMoistureD1(round(m1)); rp.setMoistureD2(round(m2));
        rp.setMoistureD3(round(m3)); rp.setMoistureBB(round(mbb));
        rp.setMoistureContent(round((m1 + m2 + m3 + mbb) / 4.0));
        rp.setDryD1(round(d1)); rp.setDryD2(round(d2)); rp.setDryD3(round(d3)); rp.setDryBigBulk(round(bb));
        rp.setDryLoss(round(rolled - dryTotal));
        rp.setDryingCompleted(true);
        rollingRepo.save(rp);

        pb.setInletTemperature(rp.getInletTemperature());
        pb.setOutletTemperature(rp.getOutletTemperature());
        pb.setMoistureContent(rp.getMoistureContent());
        pb.setMoistureD1(rp.getMoistureD1()); pb.setMoistureD2(rp.getMoistureD2());
        pb.setMoistureD3(rp.getMoistureD3()); pb.setMoistureBB(rp.getMoistureBB());
        double oldActual = nz(pb.getActualMadeTea());
        double newActual = round(dryTotal);

        pb.setDryDhool1(rp.getDryD1()); pb.setDryDhool2(rp.getDryD2());
        pb.setDryDhool3(rp.getDryD3()); pb.setDryBigBulk(rp.getDryBigBulk());
        pb.setDryingLoss(rp.getDryLoss());
        pb.setActualMadeTea(newActual);
        if (dryingDate != null && !dryingDate.isBlank()) {
            try {
                pb.setDryingDate(LocalDate.parse(dryingDate.trim()));
            } catch (Exception ignored) {}
        } else if (pb.getDryingDate() == null) {
            pb.setDryingDate(LocalDate.now());
        }
        if ("PENDING".equals(pb.getStatus()) && dryTotal > 0) {
            pb.setStatus("DRYING");
        }
        productionRepo.save(pb);

        if ("CONSOLIDATED".equals(pb.getStatus()) && pb.getStockProductionId() != null
                && Math.abs(newActual - oldActual) > 0.005) {
            stockProductionRepo.findById(pb.getStockProductionId()).ifPresent(sp -> {
                double delta = newActual - oldActual;
                sp.setTotal(Math.max(0.0, round(nz(sp.getTotal()) + delta)));
                if (sp.getNotTestedQty() != null && sp.getNotTestedQty() > 0) {
                    sp.setNotTestedQty(Math.max(0.0, round(sp.getNotTestedQty() + delta)));
                }
                stockProductionRepo.save(sp);
            });
        }
        NotificationEvent ev = new NotificationEvent();
        ev.setEventType("DRYING_CORRECTION");
        ev.setMessage(username + " edited drying record for batch " + pb.getProductionId()
                + ": dry output " + round(oldDry) + "kg -> " + round(dryTotal) + "kg");
        notificationRepo.save(ev);
        ra.addFlashAttribute("successMessage", "Drying record updated.");
        return "redirect:/qa-drying-records";
    }

    @PostMapping("/qa/drying/reset")
    public String resetDrying(@RequestParam Long id, HttpSession session, RedirectAttributes ra) {
        if (!"QA".equals(session.getAttribute("role"))) return "redirect:/login";
        String username = (String) session.getAttribute("username");
        Admin admin = (username != null) ? adminRepo.findByUsername(username) : null;
        if (admin == null || !permissionService.hasPermission(admin, "QA_RESET_DRYING_RECORD")) {
            ra.addFlashAttribute("error", "You don't have permission to reset drying records.");
            return "redirect:/qa-drying-records";
        }
        ProductionBatch pb = productionRepo.findById(id).orElse(null);
        RollingPoint rp = (pb != null) ? findRollingFor(pb) : null;
        if (pb == null || rp == null) {
            ra.addFlashAttribute("error", "Drying record or its rolling record was not found.");
            return "redirect:/qa-drying-records";
        }
        if (!"DRYING".equals(pb.getStatus()) || isLocked(pb)) {
            ra.addFlashAttribute("error", "Only batches still awaiting QA approval can be reset.");
            return "redirect:/qa-drying-records";
        }

        rp.setTemperature(0.0);
        rp.setInletTemperature(0.0);
        rp.setOutletTemperature(0.0);
        rp.setMoistureD1(0.0); rp.setMoistureD2(0.0); rp.setMoistureD3(0.0); rp.setMoistureBB(0.0);
        rp.setMoistureContent(0.0);
        rp.setDryD1(null); rp.setDryD2(null); rp.setDryD3(null); rp.setDryBigBulk(null);
        rp.setDryLoss(null);
        rp.setDryingCompleted(false);
        rollingRepo.save(rp);

        pb.setTemperature(0.0);
        pb.setInletTemperature(0.0);
        pb.setOutletTemperature(0.0);
        pb.setMoistureContent(0.0);
        pb.setMoistureD1(0.0); pb.setMoistureD2(0.0); pb.setMoistureD3(0.0); pb.setMoistureBB(0.0);
        pb.setDryDhool1(0.0); pb.setDryDhool2(0.0); pb.setDryDhool3(0.0); pb.setDryBigBulk(0.0);
        pb.setDryingLoss(0.0);
        pb.setHumidity(0.0);
        pb.setDryingDate(null);
        pb.setProcessedByQA(false);
        pb.setStatus("PENDING");
        productionRepo.save(pb);

        NotificationEvent ev = new NotificationEvent();
        ev.setEventType("DRYING_RESET");
        ev.setMessage(username + " reset the drying record for batch " + pb.getProductionId()
                + ". The rolling officer needs to re-enter drying data.");
        notificationRepo.save(ev);
        ra.addFlashAttribute("successMessage", "Drying data cleared. The officer can re-enter it from the Drying tab.");
        return "redirect:/qa-drying-records";
    }

    // PRIVATE HELPERS
    private double getGradeValueFromBalance(BlendBalance balance, String grade) {
        if (balance == null || grade == null) return 0.0;
        Double value = switch (grade.toUpperCase()) {
            case "OP1"    -> balance.getOp1();
            case "OPA"    -> balance.getOpa();
            case "BOP1"   -> balance.getBop1();
            case "PEKOE"  -> balance.getPekoe();
            case "BOP"    -> balance.getBop();
            case "BOPF"   -> balance.getBopf();
            case "EB"     -> balance.getEb();
            case "FFSP"   -> balance.getFfsp();
            case "FFEXS"  -> balance.getFfexs();
            case "BOP1A"  -> balance.getBop1A();
            case "DUST"   -> balance.getDust();
            case "BM"     -> balance.getBm();
            case "BP"     -> balance.getBp();
            case "REFUSE", "REFUSEDTEA" -> balance.getRefusedTea();
            case "GT BOPF" -> balance.getGtBopf();
            case "GT OP" -> balance.getGtOp();
            case "GT OPA" -> balance.getGtOpa();
            default -> 0.0;
        };
        return (value != null) ? value : 0.0;
    }

    private double getGradeValueFromStockProduction(StockProduction sp, String grade) {
        if (sp == null || grade == null) return 0.0;
        Double value = switch (grade.toUpperCase()) {
            case "OP1"    -> sp.getOp1();
            case "OPA"    -> sp.getOpa();
            case "BOP1"   -> sp.getBop1();
            case "PEKOE"  -> sp.getPekoe();
            case "BOP"    -> sp.getBop();
            case "BOPF"   -> sp.getBopf();
            case "EB"     -> sp.getEb();
            case "FFSP"   -> sp.getFfsp();
            case "FFEXS"  -> sp.getFfexs();
            case "BOP1A"  -> sp.getBop1A();
            case "DUST"   -> sp.getDust();
            case "BM"     -> sp.getBm();
            case "BP"     -> sp.getBp();
            case "REFUSE", "REFUSEDTEA" -> sp.getRefusedTea();
            case "GT BOPF" -> sp.getBopf();
            case "GT OP" -> sp.getOp();
            case "GT OPA" -> sp.getOpa();
            default -> 0.0;
        };
        return (value != null) ? value : 0.0;
    }

    private LocalDate parseDateOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private double safeParse(String value) {
        try {
            if (value == null || value.trim().isEmpty()) return 0.0;
            return Double.parseDouble(value);
        } catch (Exception e) { return 0.0; }
    }

    private double round(double v){
        return Math.round(v * 100.0) / 100.0;
    }
}