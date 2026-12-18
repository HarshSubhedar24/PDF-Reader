# StillRead Scanner for Windows

Run the companion in Windows PowerShell with a scanner exposed by Windows Image Acquisition (WIA). It lists the scan sources reported by the driver. Resolution and duplex prompts appear for sources with compatible writable settings. Output is a standard image-based PDF with optional title, author, and subject fields.

```powershell
# List installed WIA scanners and detected scan sources
.\desktop\StillRead-Scanner.ps1 -List

# Choose a scanner and a source, then scan to a new PDF
.\desktop\StillRead-Scanner.ps1 -Output 'C:\Scans\receipt.pdf' -Title 'Receipt' -Author 'Name'

# Combine scan files already on disk, in the order provided
.\desktop\StillRead-Scanner.ps1 -Images @('front.jpg','back.jpg') -Output 'card.pdf' -Title 'Card'
```

Transfer the PDF or original scans from your desktop to Android using a standard file transfer. Choose **Open PDF** to read the PDF, or **Scan PDF** and **Import** to work with the page images.

The image-to-PDF path was checked with an independent PDF reader. WIA scanner enumeration ran on the development computer, which reported no attached WIA scanner. Flatbed scanning, feeder page sequencing, and duplex transfer still require a supported device and driver for verification. For hardware that only provides a vendor scanning application, save its scans to disk and use `-Images` or open its PDF directly in StillRead.
