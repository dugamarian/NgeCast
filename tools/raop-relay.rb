#!/usr/bin/ruby
# Local relay that lets the JVM reach an AirPlay receiver.
#
# macOS only lets Apple's own binaries talk to the local network, so the Kotlin
# sender cannot open a socket to the speaker directly. This relay sits in between:
# the JVM talks to it on the LAN address, and it forwards everything to the speaker.
#
#   ruby relay.rb <speaker ip> <our lan ip> [tcp port]
#
# Only the SDP connection line is rewritten: AirTunes wants the receiver's address
# there, not ours.

require 'socket'

$stdout.sync = true

$stdout.sync = true

SPEAKER_IP = ARGV[0] or abort "usage: relay.rb <speaker ip> <our lan ip> [tcp port]"
OUR_IP     = ARGV[1] or abort "usage: relay.rb <speaker ip> <our lan ip> [tcp port]"
TCP_PORT   = (ARGV[2] || 11024).to_i
SPEAKER_PORT = 1024

def udp_socket
  socket = UDPSocket.new
  socket.bind(OUR_IP, 0)
  socket
end

udp_audio   = udp_socket
udp_control = udp_socket
udp_timing  = udp_socket

local_ports = {
  audio:   udp_audio.addr[1],
  control: udp_control.addr[1],
  timing:  udp_timing.addr[1],
}
$speaker_ports = { audio: nil, control: nil, timing: nil }
$counts = Hash.new(0)

def forward(socket, key)
  loop do
    data, = socket.recvfrom(65_535)
    port = $speaker_ports[key]
    next if port.nil?
    socket.send(data, 0, SPEAKER_IP, port)
    $counts[key] += 1
  end
rescue StandardError => e
  warn "udp #{key}: #{e.message}"
end

Thread.new { forward(udp_audio, :audio) }
Thread.new { forward(udp_control, :control) }
Thread.new { forward(udp_timing, :timing) }

Thread.new do
  loop do
    sleep 2
    puts "forwarded: #{$counts.inspect}" unless $counts.empty?
  end
end

def read_headers(io)
  headers = +''
  while (line = io.gets)
    headers << line
    return headers if line == "\r\n"
  end
  nil
end

def body_length(headers)
  headers[/Content-Length:\s*(\d+)/i, 1].to_i
end

server = TCPServer.new(OUR_IP, TCP_PORT)
puts "relay listening on #{OUR_IP}:#{TCP_PORT} -> #{SPEAKER_IP}:#{SPEAKER_PORT}"
puts "udp audio=#{local_ports[:audio]} control=#{local_ports[:control]} timing=#{local_ports[:timing]}"

loop do
  client = server.accept
  Thread.new(client) do |downstream|
    begin
      upstream = TCPSocket.new(SPEAKER_IP, SPEAKER_PORT)

      Thread.new do
        loop do
          headers = read_headers(downstream)
          break if headers.nil?
          body = body_length(headers) > 0 ? downstream.read(body_length(headers)) : nil
          if body
            # The SDP connection line has to carry the receiver's address.
            body = body.lines.map { |line|
              line.start_with?('c=') ? line.sub("IN IP4 #{OUR_IP}", "IN IP4 #{SPEAKER_IP}") : line
            }.join
          end
          upstream.write(headers)
          upstream.write(body) if body
        end
      rescue StandardError => e
        warn "downstream: #{e.message}"
      end

      loop do
        headers = read_headers(upstream)
        break if headers.nil?
        body = body_length(headers) > 0 ? upstream.read(body_length(headers)) : nil
        if headers =~ /^Transport:/i
          # Hand the sender our own UDP ports and remember the speaker's.
          $speaker_ports[:audio]   = headers[/server_port=(\d+)/, 1].to_i
          $speaker_ports[:control] = headers[/control_port=(\d+)/, 1].to_i
          $speaker_ports[:timing]  = headers[/timing_port=(\d+)/, 1].to_i
          puts "speaker ports: #{$speaker_ports.inspect}"
          headers = headers
                     .gsub(/server_port=\d+/, "server_port=#{local_ports[:audio]}")
                     .gsub(/control_port=\d+/, "control_port=#{local_ports[:control]}")
                     .gsub(/timing_port=\d+/, "timing_port=#{local_ports[:timing]}")
        end
        downstream.write(headers)
        downstream.write(body) if body
      end
    rescue StandardError => e
      warn "session: #{e.message}"
    ensure
      downstream.close rescue nil
      puts "session closed, forwarded: #{$counts.inspect}"
    end
  end
end
