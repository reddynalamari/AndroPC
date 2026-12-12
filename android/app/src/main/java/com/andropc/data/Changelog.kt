package com.andropc.data

const val CHANGELOG_REV = 1

enum class ChangeKind { New, Improved, Removed }

data class ChangeEntry(val rev: Int, val kind: ChangeKind, val title: String, val detail: String)

val Changelog = listOf(
    ChangeEntry(1, ChangeKind.New, "QR instant pairing", "Scan the QR code on Windows PC to verify certificates and connect in one step."),
    ChangeEntry(1, ChangeKind.New, "Encrypted Wi-Fi transfers", "Send and receive files, folders, and clipboard snippets with TLS and SHA-256 verification."),
    ChangeEntry(1, ChangeKind.New, "Share from any app", "Use the Android Share Sheet to send photos, videos, documents, or links straight to your PC."),
)

fun unseenChanges(seenRev: Int): List<ChangeEntry> = Changelog.filter { it.rev > seenRev }
