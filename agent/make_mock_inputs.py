"""Generates the 4 mock multimodal inputs from the problem statement."""
from PIL import Image, ImageDraw, ImageFont, ImageFilter
from reportlab.lib.pagesizes import A4
from reportlab.pdfgen import canvas
import random
out = __file__.rsplit("/", 1)[0] + "/mock_inputs/"
F = "/usr/share/fonts/truetype/dejavu/"
reg, bold, ital = (ImageFont.truetype(F + n, s) for n, s in
    [("DejaVuSans.ttf", 26), ("DejaVuSans-Bold.ttf", 32), ("DejaVuSans-Oblique.ttf", 26)])

def page(lines, name, fmt, angle):
    img = Image.new("RGB", (1100, 900), (250, 246, 236)); d = ImageDraw.Draw(img)
    y = 40
    for text, font, col in lines:
        d.text((60, y), text, font=font, fill=col); y += 52
    random.seed(7)                       # "crumpled" look: creases + noise
    for _ in range(6):
        x = random.randint(0, 1100); d.line([(x, 0), (x + random.randint(-80, 80), 900)], fill=(225, 220, 208), width=2)
    img = img.rotate(angle, expand=True, fillcolor=(235, 232, 222)).filter(ImageFilter.GaussianBlur(0.6))
    img.save(out + name, fmt, quality=92) if fmt == "JPEG" else img.save(out + name, fmt)

K, B = (20, 20, 20), (20, 40, 160)
page([("WellCare Physio Clinic, Mumbai", bold, K), ("Invoice No: INV-2026-0457", reg, K),
      ("Patient Name: Priya Sen", reg, K), ("Date of Service: 2026-11-02", reg, K),
      ("Date of Service: 2026-11-09", reg, K), ("Date of Service: 2026-11-16", reg, K),
      ("Physical Therapy Evaluation  Rs. 5,000", reg, K),
      ("Therapeutic Exercise (6 sessions)  Rs. 25,000", reg, K),
      ("Total Amount: Rs. 30,000", bold, K),
      ("note: bal. unpaid - pls clear by 15 Dec (Accts)", ital, B)], "priya_pt_invoice.png", "PNG", 1.5)
page([("Dr. R. Menon, Orthopaedic Surgery", bold, K), ("Surgeon Billing Sheet", reg, K),
      ("Patient Name: Aarav Sen", reg, K), ("Planned Surgery Date: 2026-12-20", reg, K),
      ("CPT 29888 Arthroscopically aided ACL reconstruction Rs. 3,50,000", reg, K),
      ("CPT 29881 Arthroscopy knee surgical with meniscectomy Rs. 1,00,000", reg, K),
      ("Estimated Total: Rs. 4,50,000", bold, K)], "surgeon_estimate.jpg", "JPEG", -1.0)

c = canvas.Canvas(out + "aarav_mri_report.pdf", pagesize=A4); t = c.beginText(60, 780); t.setFont("Helvetica", 12)
for l in ["City Radiology Centre - MRI Knee (Right)", "Patient Name: Aarav Sen", "Report Date: 2026-11-10", "",
          "Findings: Complete tear of the anterior cruciate ligament (ACL).",
          "Tear of the posterior horn of the medial meniscus.", "",
          "Impression: Complete ACL tear with medial meniscus tear."]:
    t.textLine(l)
c.drawText(t); c.save()

open(out + "user_query.txt", "w").write(
 "Hi DuCO-Agent, I need to get my knee operated on soon, and Priya has some physical therapy bills lying around. "
 "We have Insurer1 (Plan A) and Insurer2 (Plan B). Can you help us figure out which plan pays first for my surgery and her bills? "
 "How much will we actually have to pay out of our own pocket? Also, we need the pre-auth letters generated for both insurers "
 "so we don't end up with a claim rejection. Please help!")
