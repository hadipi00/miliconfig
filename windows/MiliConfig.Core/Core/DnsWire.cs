using System.Text;

namespace MiliConfig.Core;

/// <summary>
/// DNS wire-format (RFC 1035) helpers for RFC 8484 DoH payloads — build an A query, parse A
/// answers. All parsing is bounds-checked; malformed/truncated input yields an empty list.
/// Hosts are ASCII domain names (config-provided); IDN/punycode conversion is intentionally
/// out of scope for this client.
/// </summary>
public static class DnsWire
{
    /// <summary>Minimum size of a syntactically complete DNS message.</summary>
    public const int HeaderSize = 12;

    /// <summary>Build a standard recursive A query for <paramref name="host"/> with transaction id <paramref name="id"/>.</summary>
    public static byte[] BuildQueryA(string host, ushort id)
    {
        if (string.IsNullOrWhiteSpace(host)) throw new ArgumentException("host required", nameof(host));
        var clean = host.Trim().TrimEnd('.');
        var b = new List<byte>(64);

        b.Add((byte)(id >> 8)); b.Add((byte)(id & 0xFF));   // ID
        b.Add(0x01); b.Add(0x00);                            // flags: RD=1
        b.Add(0x00); b.Add(0x01);                            // QDCOUNT = 1
        b.Add(0x00); b.Add(0x00);                            // ANCOUNT = 0
        b.Add(0x00); b.Add(0x00);                            // NSCOUNT = 0
        b.Add(0x00); b.Add(0x00);                            // ARCOUNT = 0

        foreach (var label in clean.Split('.'))
        {
            var lb = Encoding.ASCII.GetBytes(label);
            if (lb.Length == 0 || lb.Length > 63)
                throw new ArgumentException($"invalid host label '{label}'", nameof(host));
            b.Add((byte)lb.Length);
            b.AddRange(lb);
        }
        b.Add(0x00);                                         // root label
        b.Add(0x00); b.Add(0x01);                            // QTYPE = A
        b.Add(0x00); b.Add(0x01);                            // QCLASS = IN

        return b.ToArray();
    }

    /// <summary>Extract dotted-quad IPv4 addresses from A records of a DNS reply (tolerates compression pointers).</summary>
    public static List<string> ParseAAnswers(byte[]? message)
        => ParseARecords(message).Select(r => r.Ip).ToList();

    /// <summary>Extract A records as (ip, ttl-seconds) pairs — the TTL feeds the DoH cache.</summary>
    public static List<(string Ip, uint Ttl)> ParseARecords(byte[]? message)
    {
        var result = new List<(string, uint)>();
        if (message is null || message.Length < HeaderSize) return result;

        var qd = ReadU16(message, 4);
        var an = ReadU16(message, 6);
        var off = HeaderSize;

        for (var i = 0; i < qd && off < message.Length; i++)
        {
            off = SkipName(message, off);
            if (off < 0 || off + 4 > message.Length) return result;
            off += 4; // QTYPE + QCLASS
        }

        for (var i = 0; i < an; i++)
        {
            off = SkipName(message, off);
            if (off < 0 || off + 10 > message.Length) return result;
            var type = ReadU16(message, off);
            var ttl = (uint)((ReadU16(message, off + 4) << 16) | ReadU16(message, off + 6));
            var rdlen = ReadU16(message, off + 8);
            off += 10;
            if (off + rdlen > message.Length) return result;
            if (type == 1 && rdlen == 4)
                result.Add(($"{message[off]}.{message[off + 1]}.{message[off + 2]}.{message[off + 3]}", ttl));
            off += rdlen;
        }
        return result;
    }

    /// <summary>Transport-level response code (RCODE) of a DNS reply, or -1 when the message is too short.</summary>
    public static int ResponseCode(byte[]? message)
        => message is { Length: >= HeaderSize } ? message[3] & 0x0F : -1;

    /// <summary>True when the QR bit is set (i.e. the message is a response, not a query).</summary>
    public static bool IsResponse(byte[]? message)
        => message is { Length: >= HeaderSize } && (message[2] & 0x80) != 0;

    /// <summary>Advance past a (possibly compressed) owner name. Returns the offset after the name,
    /// or -1 on malformed/overrunning input. Compression pointers are consumed as 2 bytes — safe
    /// because they only ever point backwards to earlier names.</summary>
    private static int SkipName(byte[] m, int off)
    {
        var guard = 0;
        while (off < m.Length)
        {
            var len = m[off];
            if (len == 0) return off + 1;
            if ((len & 0xC0) == 0xC0) return off + 2 <= m.Length ? off + 2 : -1;
            if ((len & 0xC0) != 0) return -1; // reserved label types → malformed
            off += 1 + len;
            if (++guard > 128) return -1;     // runaway name loop protection
        }
        return -1;
    }

    private static int ReadU16(byte[] m, int off)
        => off >= 0 && off + 1 < m.Length ? (m[off] << 8) | m[off + 1] : 0;
}
